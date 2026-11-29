package ticketlite

import at.favre.lib.crypto.bcrypt.BCrypt
import org.slf4j.LoggerFactory

/**
 * Synthetic (load-test) data: docs/design/2026-11-29-load-testing.md.
 *   - users lt-0001 … lt-NNNN, flagged synthetic, created at api start (LOADTEST_USERS)
 *   - retention in the worker: synthetic orders older than SYNTHETIC_RETENTION_MINUTES are deleted,
 *     the synthetic concerts' inventory is recomputed, and their Redis gate keys are dropped (the gate
 *     reloads them from Postgres on next use), so data does not accumulate and per-user limits reset.
 */
private val log = LoggerFactory.getLogger("ticketlite.synthetic")

fun syntheticUsername(i: Int) = "lt-%04d".format(i)

/** Creates (or updates the password of) the synthetic users. One bcrypt hash for all: start-up stays fast on a Pi. */
fun seedSyntheticUsers(db: Db, count: Int, password: String?) {
    if (count <= 0) return
    if (password.isNullOrBlank()) {
        log.error("LOADTEST_USERS={} but LOADTEST_PASSWORD is empty: no synthetic users created", count)
        return
    }
    val hash = BCrypt.withDefaults().hashToString(10, password.toCharArray())
    db.tx { c ->
        for (i in 1..count) {
            c.update(
                """insert into users (username, password_hash, display_name, synthetic) values (?, ?, ?, true)
                   on conflict (username) do update set password_hash = excluded.password_hash where users.synthetic""",
                syntheticUsername(i), hash, "Load test ${"%04d".format(i)}",
            )
        }
    }
    log.info("synthetic users ready: {}", count)
}

/** Runs [run] at most every [everyMs]; the clock is injectable for tests. */
class Every(private val everyMs: Long, private val now: () -> Long = System::currentTimeMillis) {
    private var last = Long.MIN_VALUE / 2
    fun due(): Boolean = (now() - last >= everyMs).also { if (it) last = now() }
}

class SyntheticRetention(
    private val db: Db,
    private val gate: RedisGate,
    private val retentionMinutes: Long,
    everyMs: Long,
) {
    private val schedule = Every(everyMs)

    /** Called from the worker loop; never throws (a failed cleanup is retried at the next interval). */
    fun maybeRun() {
        if (!schedule.due()) return
        runCatching { run() }.onFailure { log.warn("synthetic cleanup failed, retrying later", it) }
    }

    /** Returns the number of orders deleted, or -1 when another worker is doing it right now. */
    fun run(): Int = db.read { c ->
        // two workers: only one cleans (a session-level advisory lock, released in finally)
        val got = c.queryOne("select pg_try_advisory_lock(?)", LOCK_ID) { it.getBoolean(1) } ?: false
        if (!got) return@read -1
        try {
            var deleted = 0
            while (true) { // small batches: short locks, no long transaction on the primary
                val n = c.update(
                    """delete from orders where id in (
                         select o.id from orders o join users u on u.id = o.user_id
                         where u.synthetic and o.created_at < now() - make_interval(mins => ?) limit $BATCH)""",
                    retentionMinutes.toInt(),
                )
                deleted += n
                if (n < BATCH) break
            }
            val concertIds = recomputeInventory()
            dropGateKeys(concertIds)
            Metrics.syntheticCleanup(deleted)
            log.info("synthetic cleanup: {} orders deleted, {} concerts recomputed", deleted, concertIds.size)
            deleted
        } finally {
            c.queryOne("select pg_advisory_unlock(?)", LOCK_ID) { it.getBoolean(1) }
        }
    }

    /**
     * available = total - confirmed, per synthetic concert. The rows are locked FIRST (same lock the
     * worker takes to confirm), then summed in a new statement: a confirmation committing meanwhile is
     * counted. (A single UPDATE with a sub-select would sum from its start snapshot and could miss it.)
     */
    private fun recomputeInventory(): List<Long> = db.tx { c ->
        val ids = c.queryList("select id from concerts where synthetic order by id for update") { it.getLong(1) }
        c.update(
            """update concerts k set available = k.total_tickets - coalesce(
                 (select sum(o.quantity) from orders o where o.concert_id = k.id and o.status = 'CONFIRMED'), 0)
               where k.synthetic""",
        )
        ids
    }

    private fun dropGateKeys(concertIds: List<Long>) {
        if (concertIds.isEmpty()) return
        val users = db.read { c -> c.queryList("select id from users where synthetic") { it.getLong(1) } }
        val keys = concertIds.map { RedisGate.inventoryKey(it) } +
            users.flatMap { u -> concertIds.map { RedisGate.holdKey(u, it) } }
        keys.chunked(500).forEach { gate.jedis.del(*it.toTypedArray()) }
    }

    companion object {
        const val BATCH = 5_000
        const val LOCK_ID = 7_301_129L // any constant, only used by this job
    }
}
