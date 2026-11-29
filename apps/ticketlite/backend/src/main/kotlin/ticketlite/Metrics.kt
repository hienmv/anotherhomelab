package ticketlite

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration

/**
 * Business metrics, exposed at GET /metrics (Prometheus text format, scraped by VictoriaMetrics).
 * /metrics is not routed by the public Ingress (only /api and / are), so it stays in-cluster.
 *
 *   ticketlite_order_requests_total{result,synthetic} api: accepted | sold_out | limit | invalid; synthetic = load test
 *   ticketlite_orders_processed_total{status,reason,synthetic} worker: CONFIRMED | FAILED (+ reason)
 *   ticketlite_tickets_sold_total{synthetic}      worker: confirmed ticket count (synthetic = load test)
 *   ticketlite_order_process_seconds              worker: time to confirm/fail one order
 *   ticketlite_inventory_available{concert}       api: Redis gate per concert
 *   ticketlite_queue_lag / _pending               worker: stream backlog / unacked messages
 *   ticketlite_dependency_unavailable_total{dependency} api: requests answered 503 (postgres | redis down)
 */
object Metrics {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    private val processTimer: Timer = Timer.builder("ticketlite.order.process")
        .description("Time for a worker to confirm or fail one order")
        .publishPercentileHistogram()
        .maximumExpectedValue(Duration.ofSeconds(10))
        .register(registry)

    init {
        // Create every counter at 0 up front. A series that first appears with value N has no
        // "before" sample, so increase()/rate() treat its first N events as zero (seen 2026-11-09:
        // dashboard showed 8 accepted orders instead of 18).
        for (synthetic in listOf("false", "true")) listOf("accepted", "sold_out", "limit", "invalid").forEach {
            registry.counter("ticketlite.order.requests", "result", it, "synthetic", synthetic)
        }
        for (synthetic in listOf("false", "true")) {
            listOf(OrderStatus.CONFIRMED to "none", OrderStatus.FAILED to "SOLD_OUT", OrderStatus.FAILED to "LIMIT").forEach { (status, reason) ->
                registry.counter("ticketlite.orders.processed", "status", status, "reason", reason, "synthetic", synthetic)
            }
            registry.counter("ticketlite.tickets.sold", "synthetic", synthetic)
        }
        registry.counter("ticketlite.synthetic.orders.deleted")
        listOf("postgres", "redis").forEach { registry.counter("ticketlite.dependency.unavailable", "dependency", it) }
    }

    fun bindJvm() {
        JvmMemoryMetrics().bindTo(registry)
        JvmGcMetrics().bindTo(registry)
        ProcessorMetrics().bindTo(registry)
    }

    fun orderRequest(result: String, synthetic: Boolean = false) =
        registry.counter("ticketlite.order.requests", "result", result, "synthetic", synthetic.toString()).increment()

    fun syntheticCleanup(ordersDeleted: Int) = registry.counter("ticketlite.synthetic.orders.deleted").increment(ordersDeleted.toDouble())

    fun dependencyUnavailable(dependency: String) =
        registry.counter("ticketlite.dependency.unavailable", "dependency", dependency).increment()

    fun orderProcessed(status: String, reason: String?, quantity: Int, durationNanos: Long, synthetic: Boolean = false) {
        val s = synthetic.toString()
        registry.counter("ticketlite.orders.processed", "status", status, "reason", reason ?: "none", "synthetic", s).increment()
        if (status == OrderStatus.CONFIRMED) registry.counter("ticketlite.tickets.sold", "synthetic", s).increment(quantity.toDouble())
        processTimer.record(Duration.ofNanos(durationNanos))
    }

    fun gauge(name: String, vararg tags: String, value: () -> Number?) {
        Gauge.builder(name) { value()?.toDouble() ?: Double.NaN }.tags(*tags).register(registry)
    }

    fun scrape(): String = registry.scrape()
}
