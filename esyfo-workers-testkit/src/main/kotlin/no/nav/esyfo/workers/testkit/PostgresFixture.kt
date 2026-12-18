package no.nav.esyfo.workers.testkit

import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import javax.sql.DataSource

/** Isolated PostgreSQL with the same Flyway resources that ship in the runtime JAR. */
public class PostgresFixture(
    image: String = System.getenv("WORKERS_POSTGRES_IMAGE") ?: "postgres:17-alpine",
    installOutbox: Boolean = true,
) : AutoCloseable {
    private val postgres = PostgreSQLContainer(image)
    public val dataSource: DataSource
    public val database: Database

    init {
        try {
            postgres.start()
            dataSource =
                PGSimpleDataSource().apply {
                    setURL(postgres.jdbcUrl)
                    user = postgres.username
                    password = postgres.password
                }
            if (installOutbox) migrate()
            database = Database.connect(dataSource)
        } catch (cause: Throwable) {
            postgres.close()
            throw cause
        }
    }

    public fun migrate(target: String? = null) {
        val config =
            Flyway
                .configure()
                .dataSource(dataSource)
                .locations("classpath:esyfo-workers/migrations")
        if (target != null) config.target(target)
        config.load().migrate()
    }

    /** Move one live lease into the past without sleeping or changing a pod's clock. */
    public fun expire(id: java.util.UUID) {
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    "UPDATE outbox SET lease_until = clock_timestamp() - interval '1 second' WHERE uuid = ? AND status = 'CLAIMED'",
                ).use {
                    it.setObject(1, id)
                    check(it.executeUpdate() == 1) { "Expected a claimed row" }
                }
        }
    }

    override fun close() {
        try {
            TransactionManager.closeAndUnregister(database)
        } finally {
            postgres.close()
        }
    }
}
