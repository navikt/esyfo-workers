package no.nav.esyfo.workers.outbox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import no.nav.esyfo.workers.exposed.LeaseColumns
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.json.jsonb

/** Flyway owns DDL. Do not call SchemaUtils.create on the library's internal mapping. */
internal object OutboxTable : Table("outbox") {
    val id = javaUUID("uuid")
    val type = text("message_type")
    val dedupKey = text("dedup_key")
    val externalRef = text("external_ref")
    val payload = jsonb<JsonObject>("payload", { it.toString() }, { Json.parseToJsonElement(it).jsonObject })
    val status = text("status")
    val availableAt = timestampWithTimeZone("available_at")
    val token = javaUUID("claim_token").nullable()
    val deadline = timestampWithTimeZone("lease_until").nullable()
    val failureCount = integer("failure_count")
    val lastFailureAt = timestampWithTimeZone("last_failure_at").nullable()
    val createdAt = timestampWithTimeZone("created_at")
    val completedAt = timestampWithTimeZone("completed_at").nullable()
    val cancellationReason = text("cancellation_reason").nullable()
    val failureCode = text("failure_code").nullable()
    val lease = LeaseColumns(id, token, deadline)
    override val primaryKey = PrimaryKey(id)
}
