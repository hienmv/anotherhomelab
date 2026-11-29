-- Synthetic (load-test) users and concerts, docs/design/2026-11-29-load-testing.md.
-- Expand-only: new columns with defaults, so pods of the previous version keep working during a rollout.
-- Real users never see synthetic concerts; synthetic users see only synthetic ones (Repo, Api).
alter table users    add column synthetic boolean not null default false;
alter table concerts add column synthetic boolean not null default false;

-- Large inventory so a load test measures the system, not a sell-out. One hot concert keeps the
-- per-person limit of a real rush (2 instead of 6).
insert into concerts (title, artist, venue, starts_at, price_cents, total_tickets, available, hot, synthetic) values
  ('[load test] Steady',  'k6', 'Synthetic Hall', '2030-01-01 19:00+09', 500000, 1000000, 1000000, false, true),
  ('[load test] Rush',    'k6', 'Synthetic Hall', '2030-01-02 19:00+09', 900000, 1000000, 1000000, true,  true),
  ('[load test] Classic', 'k6', 'Synthetic Hall', '2030-01-03 19:00+09', 700000, 1000000, 1000000, false, true);

-- retention deletes synthetic orders by age (Synthetic.kt)
create index orders_created on orders (created_at);
