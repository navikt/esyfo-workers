package no.nav.esyfo.workers.exposed

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import java.time.Instant
import java.time.OffsetDateTime

/** Short, standalone transaction for worker state. Domain changes use their existing transaction. */
public suspend fun <T> Database.workerTransaction(
    timeoutSeconds: Int = 10,
    isolation: Int = Connection.TRANSACTION_READ_COMMITTED,
    block: JdbcTransaction.() -> T,
): T {
    require(timeoutSeconds > 0)
    check(TransactionManager.currentOrNull() == null) { "Worker must start outside an existing transaction" }
    return withContext(Dispatchers.IO) {
        transaction(db = this@workerTransaction, transactionIsolation = isolation) {
            maxAttempts = 1
            queryTimeout = timeoutSeconds
            exec("SET LOCAL statement_timeout = '${timeoutSeconds}s'")
            block()
        }
    }
}

internal fun JdbcTransaction.jdbc(): Connection {
    check(TransactionManager.currentOrNull() === this) { "Expected the active Exposed transaction" }
    return (connection.connection as Connection).also {
        check(!it.autoCommit) { "Auto-commit cannot be used for queue operations" }
    }
}

public fun JdbcTransaction.databaseTime(): Instant {
    jdbc()
    return checkNotNull(
        exec("SELECT clock_timestamp()") { rows ->
            check(rows.next())
            rows.getObject(1, OffsetDateTime::class.java).toInstant()
        },
    )
}
