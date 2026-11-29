package ticketlite

import kotlin.test.Test
import kotlin.test.assertTrue

/** The Grafana dashboard queries these exact names; a rename must fail the build. */
class MetricsTest {
    @Test
    fun `exports the metric names the dashboard uses`() {
        Metrics.orderRequest("accepted")
        Metrics.orderProcessed(OrderStatus.CONFIRMED, null, quantity = 2, durationNanos = 1_000_000)
        Metrics.orderProcessed(OrderStatus.FAILED, "SOLD_OUT", quantity = 1, durationNanos = 1_000_000)
        Metrics.gauge("ticketlite.inventory.available", "concert", "Test", "hot", "true") { 5 }

        val text = Metrics.scrape()
        listOf(
            // synthetic: load-test traffic (docs/design/2026-11-29-load-testing.md); dashboards sum or filter it
            """ticketlite_order_requests_total{result="accepted",synthetic="false"}""",
            """ticketlite_order_requests_total{result="accepted",synthetic="true"} 0.0""",
            "ticketlite_synthetic_orders_deleted_total 0.0",
            """ticketlite_orders_processed_total{reason="none",status="CONFIRMED",synthetic="false"}""",
            """ticketlite_orders_processed_total{reason="SOLD_OUT",status="FAILED",synthetic="false"}""",
            """ticketlite_tickets_sold_total{synthetic="false"} 2.0""",
            """ticketlite_tickets_sold_total{synthetic="true"} 0.0""",
            "ticketlite_order_process_seconds_bucket",
            """ticketlite_inventory_available{concert="Test",hot="true"} 5.0""",
            // pre-registered at 0 even though no "limit" request happened in this test
            """ticketlite_order_requests_total{result="limit",synthetic="false"} 0.0""",
            """ticketlite_orders_processed_total{reason="LIMIT",status="FAILED",synthetic="false"} 0.0""",
            """ticketlite_dependency_unavailable_total{dependency="redis"} 0.0""",
        ).forEach { assertTrue(it in text, "missing in /metrics: $it") }
    }
}
