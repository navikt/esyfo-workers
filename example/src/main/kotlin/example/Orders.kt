package example

import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.resolve
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import io.ktor.server.testing.testApplication
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import no.nav.esyfo.workers.exposed.workerTransaction
import no.nav.esyfo.workers.outbox.*
import no.nav.esyfo.workers.startWorkers
import no.nav.esyfo.workers.testkit.PostgresFixture
import no.nav.esyfo.workers.workers
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val orderCreated = MessageType("ORDER_CREATED")

private object Orders : Table("orders") {
    val id = javaUUID("id")
    override val primaryKey = PrimaryKey(id)
}

// Stand-in for a recipient that remembers the event ID across repeated deliveries.
private class Receipts : OutboxHandler {
    val received = ConcurrentHashMap.newKeySet<UUID>()

    override suspend fun handle(
        message: OutboxMessage,
        budget: Duration,
    ): Outcome {
        received.add(message.id)
        return Outcome.Sent
    }
}

private fun Application.orders(
    db: Database,
    registry: MeterRegistry,
    receipts: Receipts,
) {
    dependencies {
        provide<Database> { db }
        provide<MeterRegistry> { registry }
        provide<Receipts> { receipts }
        workers {
            outboxWorkers(
                OutboxRegistration(orderCreated, resolve<Receipts>(), interval = 100.milliseconds),
            )
        }
    }
    val group = startWorkers()
    routing {
        get("/internal/alive") {
            call.respond(if (group.isAlive()) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable)
        }
        post("/orders/{id}") {
            val key = UUID.fromString(call.parameters["id"])
            val inserted =
                db.workerTransaction {
                    // The domain key survives even if old terminal outbox rows are later removed.
                    val created = Orders.insertIgnore { it[id] = key }.insertedCount == 1
                    if (created) {
                        check(enqueueOutboxMessage(NewMessage(orderCreated, key.toString(), key.toString())) == EnqueueResult.INSERTED)
                    }
                    created
                }
            call.respond(if (inserted) HttpStatusCode.Created else HttpStatusCode.OK)
        }
    }
}

fun main() {
    PostgresFixture().use { postgres ->
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val receipts = Receipts()
        testApplication {
            val db = postgres.database
            db.workerTransaction { exec("CREATE TABLE orders(id uuid PRIMARY KEY)") }
            application { orders(db, registry, receipts) }
            val path = "/orders/${UUID.randomUUID()}"
            check(client.post(path).status == HttpStatusCode.Created)
            check(client.post(path).status == HttpStatusCode.OK)
            withTimeout(10.seconds) {
                while (registry
                        .find("esyfo.worker.rows")
                        .tag("result", "COMPLETED")
                        .counter()
                        ?.count() != 1.0
                ) {
                    delay(25)
                }
            }
            check(db.workerTransaction { outboxSnapshot(orderCreated).waiting } == 0L)
            check(receipts.received.size == 1)
            val stats = registry.scrape()
            check("esyfo_worker_rows_total" in stats && "esyfo_outbox_snapshot_timestamp_seconds" in stats)
            check(stats.lineSequence().any { "result=\"CLAIM_LOST\"" in it && it.endsWith(" 0.0") })
            println(stats.lines().filter { it.startsWith("esyfo_") }.joinToString("\n"))
            println("Two requests, one durable order, one receipt. Java ${Runtime.version().feature()}.")
        }
    }
}
