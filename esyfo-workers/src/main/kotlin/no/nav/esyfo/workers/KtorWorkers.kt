package no.nav.esyfo.workers

import io.ktor.server.application.Application
import io.ktor.server.plugins.di.DependencyRegistry
import io.ktor.server.plugins.di.DependencyResolver
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.resolve
import io.micrometer.core.instrument.MeterRegistry
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Register after application resources. Ktor DI closes the group before those resources. */
public fun DependencyRegistry.workers(
    shutdownTimeout: Duration = 5.seconds,
    create: suspend DependencyResolver.() -> List<BackgroundWorker>,
) {
    provide<WorkerGroup> {
        WorkerGroup(create(), resolve<MeterRegistry>(), shutdownTimeout)
    }
}

/** Invoke explicitly after migrations. Reading liveness or resolving a dependency never starts work. */
public fun Application.startWorkers(): WorkerGroup {
    val group: WorkerGroup by dependencies
    group.start(this)
    return group
}
