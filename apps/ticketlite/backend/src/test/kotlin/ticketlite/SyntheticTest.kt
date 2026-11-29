package ticketlite

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pure parts of the synthetic-data code; the SQL is tested against real Postgres in the compose e2e. */
class SyntheticTest {
    @Test
    fun `synthetic usernames are fixed-width and sortable`() {
        assertEquals("lt-0001", syntheticUsername(1))
        assertEquals("lt-0200", syntheticUsername(200))
    }

    @Test
    fun `retention runs at most once per interval`() {
        var t = 0L
        val every = Every(900_000) { t }
        assertTrue(every.due())          // first loop after start: runs
        t = 5_000; assertFalse(every.due())
        t = 899_999; assertFalse(every.due())
        t = 900_000; assertTrue(every.due())
        t = 900_001; assertFalse(every.due())
    }

    @Test
    fun `load-test settings default to off`() {
        val cfg = AppConfig.fromEnv(mapOf("SESSION_SECRET" to "00"))
        assertEquals(0, cfg.loadtestUsers)
        assertEquals(60, cfg.syntheticRetentionMinutes)
        val on = AppConfig.fromEnv(mapOf("SESSION_SECRET" to "00", "LOADTEST_USERS" to "200", "LOADTEST_PASSWORD" to "x"))
        assertEquals(200, on.loadtestUsers)
    }
}
