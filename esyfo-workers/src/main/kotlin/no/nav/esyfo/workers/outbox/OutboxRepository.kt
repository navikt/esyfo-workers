package no.nav.esyfo.workers.outbox

import no.nav.esyfo.workers.Claimed
import no.nav.esyfo.workers.Lease
import no.nav.esyfo.workers.RowResult
import no.nav.esyfo.workers.exposed.claimRows
import no.nav.esyfo.workers.exposed.databaseTime
import no.nav.esyfo.workers.exposed.finishClaim
import no.nav.esyfo.workers.exposed.jdbc
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset.UTC
import java.util.UUID
import kotlin.time.Duration
import no.nav.esyfo.workers.outbox.OutboxTable as Rows

/** Never opens a transaction. A different type may legitimately use the same deduplication key. */
public fun JdbcTransaction.enqueueOutboxMessage(message: NewMessage): EnqueueResult =
    jdbc()
        .prepareStatement(
            """
            INSERT INTO outbox (uuid, message_type, dedup_key, external_ref, available_at, payload)
            VALUES (?, ?, ?, ?, COALESCE(?::timestamptz, statement_timestamp()), ?::jsonb)
            ON CONFLICT (message_type, dedup_key) DO NOTHING
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, message.id)
            statement.setString(2, message.type.value)
            statement.setString(3, message.dedupKey)
            statement.setString(4, message.externalRef)
            statement.setObject(5, message.availableAt?.atOffset(UTC))
            statement.setString(6, message.payload.toString())
            queryTimeout?.let { statement.queryTimeout = it }
            if (statement.executeUpdate() == 1) EnqueueResult.INSERTED else EnqueueResult.DUPLICATE
        }

/** Cancel only pending commands. A handler must revalidate eligibility for work already in flight. */
public fun JdbcTransaction.cancelPending(
    type: MessageType,
    externalRef: String,
    reason: Reason,
): Int {
    val now = databaseTime().atOffset(UTC)
    return Rows.update({
        (Rows.type eq type.value) and (Rows.externalRef eq externalRef) and (Rows.status eq "READY")
    }) {
        it[status] = "CANCELLED"
        it[cancellationReason] = reason.code
        it[completedAt] = now
    }
}

public fun JdbcTransaction.claimOutbox(
    type: MessageType,
    limit: Int,
    lease: Duration,
): List<Claimed<UUID, OutboxMessage>> =
    claimRows(
        columns = Rows.lease,
        limit = limit,
        lease = lease,
        orderBy = listOf(Rows.availableAt to SortOrder.ASC, Rows.createdAt to SortOrder.ASC),
        eligible = { now ->
            (Rows.type eq type.value) and (
                ((Rows.status eq "READY") and (Rows.availableAt lessEq now)) or
                    ((Rows.status eq "CLAIMED") and (Rows.deadline lessEq now))
            )
        },
        onClaim = { it[Rows.status] = "CLAIMED" },
    ) {
        OutboxMessage(
            it[Rows.id],
            type,
            it[Rows.externalRef],
            it[Rows.payload],
            it[Rows.failureCount],
            it[Rows.createdAt].toInstant(),
            it[Rows.availableAt].toInstant(),
        )
    }

/** Completion is allowed after expiry only while the token is still current. */
public fun JdbcTransaction.finishOutbox(
    claimed: Claimed<UUID, OutboxMessage>,
    outcome: Outcome,
    retry: RetryPolicy = RetryPolicy(),
): RowResult {
    val row = claimed.value
    require(row.id == claimed.lease.id)
    val now = databaseTime()
    val at = now.atOffset(UTC)
    val guard = (Rows.status eq "CLAIMED") and (Rows.type eq row.type.value) and (Rows.failureCount eq row.failureCount)

    fun complete(
        result: RowResult,
        change: (UpdateStatement) -> Unit,
    ): RowResult = if (finishClaim(Rows.lease, claimed.lease, guard = guard, change = change)) result else RowResult.CLAIM_LOST

    // A short deferral may have expired while waiting for a connection. Never leave a
    // permanently invalid handler response reclaimable without spending the retry budget.
    val decision = if (outcome is Outcome.Deferred && !outcome.until.isAfter(now)) Outcome.Retry else outcome
    return when (decision) {
        Outcome.Sent ->
            complete(RowResult.COMPLETED) {
                it[Rows.status] = "SENT"
                it[Rows.completedAt] = at
            }
        is Outcome.Cancelled ->
            complete(RowResult.CANCELLED) {
                it[Rows.status] = "CANCELLED"
                it[Rows.completedAt] = at
                it[Rows.cancellationReason] = decision.reason.code
            }
        is Outcome.Deferred ->
            complete(RowResult.DEFERRED) {
                it[Rows.status] = "READY"
                it[Rows.availableAt] = decision.until.atOffset(UTC)
                it[Rows.failureCount] = 0
                it[Rows.lastFailureAt] = null
            }
        is Outcome.Failed ->
            complete(RowResult.FAILED) {
                it[Rows.status] = "FAILED"
                it[Rows.failureCode] = decision.reason.code
                it[Rows.completedAt] = at
            }
        Outcome.Retry -> {
            val exhausted = row.failureCount >= retry.maxFailures - 1
            complete(if (exhausted) RowResult.FAILED else RowResult.RETRY_SCHEDULED) {
                it[Rows.failureCount] = Rows.failureCount + 1
                it[Rows.lastFailureAt] = at
                if (exhausted) {
                    it[Rows.status] = "FAILED"
                    it[Rows.completedAt] = at
                    it[Rows.failureCode] = "RETRY_EXHAUSTED"
                } else {
                    it[Rows.status] = "READY"
                    it[Rows.availableAt] = at.plus(java.time.Duration.ofMillis(retry.delayAfter(row.failureCount).inWholeMilliseconds))
                }
            }
        }
    }
}

internal fun JdbcTransaction.releaseOutbox(leases: List<Lease<UUID>>) {
    jdbc()
    // Rows from the same batch have one token. Never release by key alone.
    for ((token, batch) in leases.groupBy { it.token }) {
        val ids = batch.map { it.id }
        Rows.update({ (Rows.id inList ids) and (Rows.token eq token.value) and (Rows.status eq "CLAIMED") }) {
            it[Rows.status] = "READY"
            it[Rows.token] = null
            it[Rows.deadline] = null
        }
    }
}

/** Administrative recovery after review. Compare the observed failure time to prevent stale replays. */
public fun JdbcTransaction.requeueFailed(
    id: UUID,
    failedAt: Instant,
): Boolean {
    val now = databaseTime().atOffset(UTC)
    return Rows.update({
        (Rows.id eq id) and (Rows.status eq "FAILED") and (Rows.completedAt eq failedAt.atOffset(UTC))
    }) {
        it[status] = "READY"
        it[availableAt] = now
        it[failureCount] = 0
        it[lastFailureAt] = null
        it[failureCode] = null
        it[completedAt] = null
    } == 1
}

/** Delete one bounded batch of acknowledged or cancelled rows. Unresolved failures are retained. */
public fun JdbcTransaction.deleteCompleted(
    type: MessageType,
    before: Instant,
    limit: Int,
): Int {
    require(limit > 0)
    return jdbc()
        .prepareStatement(
            """
            WITH batch AS (
                SELECT uuid FROM outbox
                WHERE message_type = ? AND status IN ('SENT', 'CANCELLED') AND completed_at < ?
                ORDER BY completed_at, uuid LIMIT ? FOR UPDATE SKIP LOCKED
            )
            DELETE FROM outbox AS o USING batch WHERE o.uuid = batch.uuid
            """.trimIndent(),
        ).use {
            it.setString(1, type.value)
            it.setObject(2, before.atOffset(UTC))
            it.setInt(3, limit)
            queryTimeout?.let { timeout -> it.queryTimeout = timeout }
            it.executeUpdate()
        }
}

public data class QueueSnapshot(
    val due: Long,
    val waiting: Long,
    val retrying: Long,
    val expired: Long,
    val failed: Long,
    val oldestDueSeconds: Double,
    val oldestWaitingSeconds: Double,
    val observedAt: Instant,
)

public fun JdbcTransaction.outboxSnapshot(type: MessageType): QueueSnapshot =
    jdbc()
        .prepareStatement(
            """
            SELECT count(*) FILTER (WHERE due), count(*) FILTER (WHERE pending),
                   count(*) FILTER (WHERE pending AND failure_count > 0),
                   count(*) FILTER (WHERE status = 'CLAIMED' AND lease_until <= statement_timestamp()),
                   count(*) FILTER (WHERE status = 'FAILED'),
                   extract(epoch FROM statement_timestamp() - min(available_at) FILTER (WHERE due)),
                   extract(epoch FROM statement_timestamp() - min(created_at) FILTER (WHERE pending)),
                   statement_timestamp()
            FROM (
                SELECT *, (status = 'READY' AND available_at <= statement_timestamp()) AS due,
                       status IN ('READY','CLAIMED') AS pending
                FROM outbox WHERE message_type = ? AND status IN ('READY','CLAIMED','FAILED')
            ) AS work
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, type.value)
            queryTimeout?.let { statement.queryTimeout = it }
            statement.executeQuery().use {
                check(it.next())
                QueueSnapshot(
                    it.getLong(1),
                    it.getLong(2),
                    it.getLong(3),
                    it.getLong(4),
                    it.getLong(5),
                    it.getDouble(6).coerceAtLeast(0.0),
                    it.getDouble(7).coerceAtLeast(0.0),
                    it.getObject(8, OffsetDateTime::class.java).toInstant(),
                )
            }
        }
