package no.nav.esyfo.workers.exposed

import no.nav.esyfo.workers.ClaimToken
import no.nav.esyfo.workers.Claimed
import no.nav.esyfo.workers.Lease
import no.nav.esyfo.workers.requirePositive
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.time.Duration

/**
 * Maps a unique key and the fencing fields of an application table. A dedicated
 * nullable deadline is cleared automatically. A shared schedule must be written
 * explicitly on every completion, including cancellation and deferral.
 */
public class LeaseColumns<K : Any, D> private constructor(
    public val id: Column<K>,
    public val token: Column<UUID?>,
    public val deadline: Column<D>,
    internal val encode: (OffsetDateTime) -> D,
    internal val onFinish: (UpdateStatement) -> Unit,
) {
    public companion object {
        public operator fun <K : Any> invoke(
            id: Column<K>,
            token: Column<UUID?>,
            deadline: Column<OffsetDateTime?>,
        ): LeaseColumns<K, OffsetDateTime?> = dedicated(id, token, deadline) { it }

        public fun <K : Any, T : Any> dedicated(
            id: Column<K>,
            token: Column<UUID?>,
            deadline: Column<T?>,
            encode: (OffsetDateTime) -> T,
        ): LeaseColumns<K, T?> = LeaseColumns(id, token, deadline, encode) { it[deadline] = null }

        /** [next] holds both the next due time and the expiry of an active reservation. */
        public fun <K : Any, T> scheduled(
            id: Column<K>,
            token: Column<UUID?>,
            next: Column<T>,
            encode: (OffsetDateTime) -> T,
        ): LeaseColumns<K, T> =
            LeaseColumns(id, token, next, encode) {
                require(it.contains(next)) { "Completion must set the next due time" }
            }
    }

    init {
        require(id.table === token.table && id.table === deadline.table)
    }

    /** Use this predicate inside the same statement as any intermediate mutation. */
    public fun owns(lease: Lease<K>): Op<Boolean> = (id eq lease.id) and (token eq lease.token.value)
}

internal val skipLocked = ForUpdateOption.PostgreSQL.ForUpdate(ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED)

/**
 * Reserve eligible rows using database time. Include expired in-progress states in [eligible].
 * [read] sees the pre-claim snapshot. The returned lease carries the new token and deadline.
 * Always pass a bounded projection for tables containing large values.
 */
public fun <K : Any, D, V : Any> JdbcTransaction.claimRows(
    columns: LeaseColumns<K, D>,
    limit: Int,
    lease: Duration,
    orderBy: List<Pair<Expression<*>, SortOrder>> = emptyList(),
    projection: List<Column<*>>? = null,
    eligible: (OffsetDateTime) -> Op<Boolean>,
    onClaim: (UpdateStatement) -> Unit = {},
    read: (ResultRow) -> V,
): List<Claimed<K, V>> {
    require(limit > 0)
    lease.requirePositive()
    val now = databaseTime().atOffset(ZoneOffset.UTC)
    val table = columns.id.table
    val query =
        if (projection == null) {
            table.selectAll()
        } else {
            require(projection.all { it.table === table })
            table.select((projection + columns.id).distinct())
        }
    val expired = LessEqOp(columns.deadline, QueryParameter(columns.encode(now), columns.deadline.columnType))
    val rows =
        query
            .where {
                eligible(now) and (columns.token.isNull() or expired)
            }.orderBy(*(orderBy + (columns.id to SortOrder.ASC)).toTypedArray())
            .limit(limit)
            .forUpdate(skipLocked)
            .toList()
    if (rows.isEmpty()) return emptyList()

    val token = ClaimToken.fresh()
    val deadline = now.plus(java.time.Duration.ofMillis(lease.inWholeMilliseconds))
    val ids = rows.map { it[columns.id] }
    val count =
        table.update({ columns.id inList ids }) { update ->
            onClaim(update)
            update[columns.token] = token.value
            update[columns.deadline] = columns.encode(deadline)
        }
    check(count == ids.size) { "Reservation count mismatch" }
    return rows.map { Claimed(Lease(it[columns.id], token, deadline.toInstant()), read(it)) }
}

/**
 * Release a reservation and persist the result in one CAS. An expired lease can acknowledge
 * until a new owner takes over unless [requireUnexpired] is set. On false, skip dependent writes.
 */
public fun <K : Any, D> JdbcTransaction.finishClaim(
    columns: LeaseColumns<K, D>,
    lease: Lease<K>,
    requireUnexpired: Boolean = false,
    guard: Op<Boolean> = Op.TRUE,
    change: (UpdateStatement) -> Unit,
): Boolean {
    jdbc()
    val owns = columns.owns(lease) and guard
    val predicate =
        if (requireUnexpired) {
            // PostgreSQL can evaluate UPDATE predicates before waiting for an unchanged, locked row.
            // Lock by identity first so the database clock is read after any such wait.
            val locked =
                columns.id.table
                    .select(columns.id)
                    .where { columns.owns(lease) }
                    .forUpdate()
                    .singleOrNull()
            if (locked == null) return false
            owns and GreaterOp(columns.deadline, CustomFunction("clock_timestamp", columns.deadline.columnType))
        } else {
            owns
        }
    return columns.id.table.update({ predicate }) { update ->
        change(update)
        update[columns.token] = null
        columns.onFinish(update)
    } == 1
}
