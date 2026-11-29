# Load testing TicketLite with synthetic traffic (T1)

| | |
|---|---|
| **Authors** | Hien V. Mai (owner), Claude (draft) |
| **Reviewers** | Hien V. Mai |
| **Status** | **Approved** 2026-11-29 (all of §9 as proposed). PR 2 (app): #49; PR 3 (k6): next |
| **Created / updated** | 2026-11-29 / 2026-11-29 |
| **Roadmap** | T1 (new: testing under load) |
| **Related** | [D1 read routing](2026-11-25-read-routing.md) (the first change to measure), [A1 replica](2026-11-22-postgres-replica.md), [U1 brief outages](2026-11-24-graceful-db-outage.md), [SLOs](../learn/11-slo.md) |

## 1. Context and scope

The data layer is changing in steps:
- A1 (live): a replica
- D1 (#43, ready): reads on the replica
- D2: synchronous replication
- later: more replicas

Each step has been checked with functional tests and short e2e runs. None has been tested **under
load**, and TicketLite's real traffic is a handful of requests an hour. So we don't know:
- how latency and errors behave when the database is busy
- what users see during a failover or a restart while people are actually buying
- whether a change made it faster or slower

Real teams answer this before and after every data-layer change: a **baseline** under a known load,
the change, then the same load again, and a comparison.

The owner asked for a script plus a scheduled job that sends a lot of requests and creates real
TicketLite data, to be used first around the D1 merge.

### What makes it non-trivial here

| Fact (checked 2026-11-29) | Consequence |
|---|---|
| The availability SLO is measured at Traefik (`traefik_service_requests_total`, `slo-rules.yaml`) | test traffic through Traefik would mix into the SLO: thousands of synthetic successes dilute the error ratio and **hide real errors** |
| 7 concerts, several almost sold out; 3 seeded users; per-user limit 2 (hot) / 6 tickets | a purchase test hits `409 SOLD_OUT` / `LIMIT` within seconds and then measures nothing |
| No sign-up, no admin API | test users and concerts must come from somewhere |
| It is the production database (backups, PITR, off-site) | synthetic orders must be marked, kept out of real users' views, and removed |
| The Redis gate keeps `inventory:<concert>` and `hold:<user>:<concert>`, reloaded from Postgres when missing | removing synthetic orders must also remove their Redis keys, or the gate keeps counting them |
| Pis share the cluster with real users | the test must stop itself before it hurts them |

Scope: TicketLite (api, worker, Postgres, Redis). Not in scope: Cloudflare, the other sites,
browser-level tests.

## 2. Goals and non-goals

| # | Goal | Measured by |
|---|---|---|
| G1 | repeatable load profiles (smoke, baseline, stress, soak) from one script in git | `k6` runs; results in Grafana |
| G2 | a **scheduled baseline**: the same load at a fixed time, so a change shows as a step in the graphs | CronJob; 7 days of baseline before D1, then after |
| G3 | **real data**: purchases go through the gate, queue, worker and Postgres, and reads hit what was written | orders by synthetic users in Postgres; worker metrics |
| G4 | **real users unaffected**: they can't see synthetic concerts or orders; the SLO is unchanged | queries as a real user; SLO dashboards don't move during a run |
| G5 | the test **stops itself** when the system degrades | k6 thresholds with `abortOnFail` |
| G6 | synthetic data **doesn't accumulate** | retention job; table and Redis key counts are flat over days |
| G7 | an on-demand **failover-under-load** run for D1/D2 | a k6 run while `kubectl cnpg promote` runs; errors/latency per second |

Non-goals:
- testing Cloudflare or the internet path (it has its own limits and terms, and we'd be load-testing someone else's network)
- a separate staging environment (no hardware for one; the homelab is the environment)
- capacity planning for real scale (the Pis are the limit, and that's fine)
- testing the web UI in a browser

## 3. Overview

```text
 k6 (CronJob "baseline", Job on demand)          namespace loadtest, node-4gb (not the data node)
   │  synthetic users lt-0001 … lt-NNNN (password: SOPS secret)
   │  HTTP directly to the Service ticketlite-api.apps:8080   ← not through Traefik: SLO untouched
   ▼
 api ──► Redis gate ──► Postgres (orders of synthetic users, on synthetic concerts) ──► worker
   │
   └─► VictoriaMetrics ◄── k6 metrics (remote write): RPS, latency p50/p95/p99, errors, per endpoint
                                     Grafana: "Load test" dashboard next to TicketLite and Postgres
 worker: retention, every 15 min: synthetic orders older than 1 h deleted + their Redis keys
```

## 4. Detailed design

### 4.1 Synthetic data, marked and isolated

Flyway migration `V3__synthetic.sql`:

```sql
alter table users    add column synthetic boolean not null default false;
alter table concerts add column synthetic boolean not null default false;
-- 3 synthetic concerts with large inventory (normal + hot limits stay realistic)
insert into concerts (..., total_tickets, available, hot, synthetic) values
  ('[load test] Steady',  ..., 1000000, 1000000, false, true),
  ('[load test] Rush',    ..., 1000000, 1000000, true,  true),   -- hot: limit 2, like a real rush
  ('[load test] Classic', ..., 1000000, 1000000, false, true);
```

| Rule | Where |
|---|---|
| synthetic users are created at api start when `LOADTEST_USERS=N` (default 0 = none), password from the Secret `ticketlite-loadtest` | `Repo.seedUsers` (bcrypt once per user, skipped when it already exists) |
| a **real** user never sees synthetic concerts; a synthetic user sees **only** synthetic concerts | `Repo.concerts`: `where synthetic = :isSyntheticUser` |
| a synthetic user can't buy a real concert, and the reverse | `POST /orders`: concert.synthetic must equal user.synthetic, else 404 (as if it didn't exist) |
| "My orders" is per user already | unchanged |

Why one flag on users and concerts rather than a separate database: the point is to measure **this**
system, with the same tables, indexes, gate and worker. The flag keeps the two populations apart.

### 4.2 Retention (G6)

The worker already has Postgres and Redis, so it does the cleanup. Every 15 min:
1. `delete from orders where user_id in (synthetic users) and created_at < now() - interval '1 hour'` (batches of 5,000, so locks stay short)
2. reset the synthetic concerts' `available` to `total_tickets − confirmed tickets`, **after** locking their rows (the lock the worker takes to confirm), so a confirmation committing meanwhile is counted; a single `UPDATE` with a sub-select would sum from its start snapshot and could miss it
3. `DEL inventory:<synthetic concert>` and `hold:<synthetic user>:<synthetic concert>`; the gate reloads them from Postgres on next use (existing `SET NX` path)

Two workers run: a Postgres advisory lock makes one of them do the cleanup per interval.

Effect: each synthetic user can buy again (per-user limit) after an hour, and tables and keys stay
bounded. Steady state at the baseline rate: a few thousand rows.

### 4.3 Load profiles (one k6 script, `apps/ticketlite/loadtest/ticketlite.js`)

Each virtual user (VU) logs in once as its own synthetic user, then loops. The mix is close to a ticket shop's:
- 70 % `GET /concerts`
- 15 % `GET /orders`
- 10 % purchase: `POST /orders`, then poll `GET /orders/{id}` until CONFIRMED/FAILED, the same flow as the web app
- 5 % `GET /auth/me`

| Profile | Load | Duration | When |
|---|---|---|---|
| `smoke` | 1 VU | 1 min | after any change to the script |
| `baseline` | 10 VUs (~20–30 req/s) | 5 min | **CronJob, every hour at :40** (away from the apply :05/:20/:35/:50, the backup 03:30 and the check) |
| `stress` | ramp 10 → 100 VUs | 15 min | on demand: where does it break? |
| `soak` | 20 VUs | 2 h | on demand: leaks, growth, retention |
| `failover` | `baseline`, plus a switchover in the middle | 10 min | on demand, for D1/D2: what users see during it |

Results the owner reads:
- req/s
- p50/p95/p99 latency per endpoint
- error rate split by type: 5xx is bad; 503 `UNAVAILABLE` during a failover is expected (U1); 409 `LIMIT`/`SOLD_OUT` is correct business behaviour and is **not** an error
- order end-to-end time, from `POST` to CONFIRMED (the queue + worker path)

### 4.4 Safety: the test protects the real users (G5)

| Guard | Value |
|---|---|
| k6 thresholds, `abortOnFail` (stress/soak too) | 5xx rate > 5 % for 30 s, or p95 > 3 s for 1 min → the run stops |
| where k6 runs | node-4gb (`nodeSelector`), never node-workstation (Postgres primary, Redis) |
| k6 pod resources | limit 500m CPU / 256Mi |
| one run at a time | CronJob `concurrencyPolicy: Forbid`; on-demand Jobs check for a running one |
| kill switch | `suspend: true` in git (Flux), or `kubectl delete job -n loadtest --all` |
| target | in-cluster Service only; never the public hostname |

### 4.5 Metrics and dashboards

- k6 sends its metrics to VictoriaMetrics by Prometheus remote write (k6 built-in output; VictoriaMetrics accepts remote write).
- Grafana's official k6 dashboard, provisioned like the others.
- The api's and the worker's business metrics get a `synthetic` label (`ticketlite_order_requests_total`, `ticketlite_orders_processed_total`, `ticketlite_tickets_sold_total`). The TicketLite dashboard's business panels show `synthetic="false"` only; processing time stays combined (system performance is what a load test should show). *(Extended during PR 2: tickets sold would otherwise count load-test purchases.)*
- The SLO needs no change: synthetic traffic doesn't pass Traefik (4.3).

### 4.6 Configuration

| What | Where |
|---|---|
| k6 version (pinned, ≥ 2 weeks old; today v2.4.0) | `k8s/apps/ticketlite/loadtest.yaml` |
| script | `apps/ticketlite/loadtest/ticketlite.js`, mounted as a ConfigMap (Kustomize `configMapGenerator`) |
| `LOADTEST_USERS` (e.g. 200) | api Deployment env |
| synthetic password | SOPS Secret `ticketlite-loadtest` in `apps` and `loadtest` (the owner seals it) |
| schedule, profile | CronJob args |

## 5. Alternatives considered

| Option | Pros | Cons | Verdict |
|---|---|---|---|
| **k6** (chosen) | scriptable (JavaScript), thresholds with abort, Prometheus remote-write output, Grafana dashboard, one static binary/image, the industry standard for HTTP load tests | another image to pin | chosen |
| Locust (Python) | Python, web UI | needs a master + workers for scale; weaker Prometheus story | rejected |
| vegeta / hey | tiny | one endpoint at a fixed rate: no login, no flow, no mix | rejected for flows; fine for one-off checks |
| through Cloudflare (public URL) | tests the full path | loads someone else's network, may trip bot protection and limits, **pollutes the SLO** | rejected |
| through Traefik with a separate ingress | tests Traefik too | the SLO regex counts every `apps-ticketlite-*` service; would need SLO changes | rejected for now (possible follow-up) |
| a staging copy of the database | no production data at all | no hardware; and then we wouldn't measure the real system | rejected |
| synthetic data without retention | simpler | unbounded growth; per-user limits block further purchases after one round | rejected |

## 6. Cross-cutting concerns

### 6.1 Security

- Synthetic users can only see and buy synthetic concerts (4.1).
- Their password is a SOPS secret, and they exist only when `LOADTEST_USERS > 0`.
- k6 has no route from the internet.

### 6.2 Privacy

No personal data: synthetic names only.

### 6.3 Reliability and SLOs

- Abort thresholds protect real users (4.4).
- The baseline is ~20–30 req/s for 5 min an hour, far below what the stress run will show as the limit (to be measured).

### 6.4 Data and backups

- Synthetic orders appear in base backups and the WAL archive. They're small, and retention keeps them to about 1 h of rows.
- A PITR restore brings them back, and retention removes them again.

### 6.5 Compatibility

- The migration only adds columns with defaults: old pods keep working during the rollout (expand-only change, roadmap O3).
- Sessions are unchanged.

### 6.6 Cost

- CPU on node-4gb for 5 min an hour.
- Metrics: k6 adds ~100 series; VictoriaMetrics handles that easily.

## 7. Rollout plan

1. **PR 1 (this doc), review.**
2. PR 2, app: migration, synthetic users and concerts, isolation, retention, `synthetic` metric label. Unit tests plus an e2e with compose.
3. PR 3, k6: script, CronJob, on-demand Job template, dashboard, Secret.
4. One week of hourly baselines (before D1).
5. Merge D1 (#43). A `failover` run during and after; compare a week of baselines.
6. Later: the same before and after D2.

## 8. Testing

| Level | What |
|---|---|
| unit | isolation queries (a real user never gets synthetic concerts and the reverse; cross-purchase → 404); retention (rows deleted, inventory recomputed, Redis keys removed) |
| e2e (compose) | `smoke` against a local stack; a real user's view unchanged; retention run → counts back down |
| in cluster | `smoke`, then `baseline` by hand while watching the SLO (must not move) and real pages |

## 9. Open questions (answered 2026-11-29: all as proposed)

| # | Question | Decision |
|---|---|---|
| Q1 | How "huge"? | baseline 10 VUs hourly; stress ramps to 100 VUs to *find* the limit, then we know the number |
| Q2 | Retention window | 1 h (per-user limit resets, tables stay small). Longer = more realistic table sizes, more data in backups |
| Q3 | Baseline schedule | hourly at :40 for 5 min. Alternative: only on demand |
| Q4 | Through Traefik as well (with an SLO exclusion)? | not now; follow-up if Traefik itself needs testing |
| Q5 | Number of synthetic users | 200 (enough for 100 VUs with distinct users) |

## 10. Future work

- Run `failover` automatically in a monthly game day (with O2's restore drill).
- Compare runs automatically: store p95 per run, alert when a deploy makes the baseline p95 worse by > 30 %.
- Browser-level synthetic checks (k6 browser) for the web UI.
