# esyfo-workers

Kjør bakgrunnsjobber i Ktor og fordel arbeid mellom podder med Exposed og PostgreSQL.
Med outbox reserverer hver pod et begrenset antall rader og frigjør forbindelsen
før den kaller en ekstern tjeneste. Stopper en pod, kan en annen overta etter fristen.

| Behov | Bruk |
| --- | --- |
| Kjør en jobb med fast pause i hver pod | [BackgroundWorker](docs/egne-tabeller.md#fast-pause-mellom-kjøringer) |
| Fordel rader fra en eksisterende tabell | [LeaseWorker og claimRows](docs/egne-tabeller.md#reserver-fra-en-domenetabell) |
| Lagre en bestilling sammen med en domeneendring og send senere | [Outbox](docs/outbox.md) |

## Kom i gang

Bruk gjerne Java 25 og PostgreSQL 18 i nye apper. Biblioteket støtter også
Java 21 og er testet med PostgreSQL 17. Se [versjonskatalogen](gradle/libs.versions.toml).

Legg til Navs pakkespeil der appen definerer Maven-kilder.

```kotlin
repositories {
    mavenCentral()
    maven("https://github-package-registry-mirror.gc.nav.no/cached/maven-release") {
        content {
            includeGroup("no.nav.esyfo.workers")
            includeGroup("no.nav.esyfo.observability")
        }
    }
}
```

Legg til avhengighetene i `build.gradle.kts`. Testpakken er valgfri.
Velg samme [publiserte versjon](https://github.com/navikt/esyfo-workers/releases)
for begge. Hvis versjonen i eksempelet ennå ikke er publisert, kan du
[prøve den lokalt](docs/utgivelse.md#prøv-en-lokal-versjon-i-en-annen-app).

```kotlin
dependencies {
    implementation("no.nav.esyfo.workers:esyfo-workers:0.1.1")
    testImplementation("no.nav.esyfo.workers:esyfo-workers-testkit:0.1.1")
}
```

## Registrer en jobb med Ktor DI

Dette eksempelet forutsetter at appen har registrert `MeterRegistry` og
implementert `sampleQueue`. Start jobbene etter migrering. Ktor DI stopper
dem når appen stenger.

```kotlin
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import no.nav.esyfo.workers.BackgroundWorker
import no.nav.esyfo.workers.startWorkers
import no.nav.esyfo.workers.workers
import kotlin.time.Duration.Companion.seconds

fun Application.queueMetrics(sampleQueue: suspend () -> Unit) {
    dependencies {
        workers {
            listOf(BackgroundWorker("queue-sample", 30.seconds) { sampleQueue() })
        }
    }
    startWorkers()
}
```

Denne jobben kjører i hver pod. For utsendinger viser [outbox-veiledningen](docs/outbox.md#registrer-en-handler)
hvordan du reserverer arbeid og bruker en stabil nøkkel ved gjentatt levering.
Appen eier domenereglene, klientene, tilkoblingspoolen og databasemigreringene.

## Kjør og test lokalt

Kjør fra roten med JDK og Docker. [Eksempelappen](example/src/main/kotlin/example/Orders.kt)
sender to like HTTP-kall til Ktors testserver og sjekker at mottakeren får én kvittering.

```sh
./gradlew stage
WORKERS_POSTGRES_IMAGE=postgres:18-alpine ./gradlew -p example run -PtestJavaVersion=25
```

Kjør `./scripts/verify.sh` for hele kontrollen. Se [bygg og utgivelse](docs/utgivelse.md)
for krav til verktøy, og [driftsveiledningen](docs/drift.md) for livstegn og alarmer.

## Henvendelser

Team eSyfo forvalter biblioteket. Still spørsmål om koden i
[GitHub Issues](https://github.com/navikt/esyfo-workers/issues).
Hold personopplysninger og hemmeligheter utenfor offentlige saker.

### For Nav-ansatte

Kontakt oss i [#esyfo på Slack](https://nav-it.slack.com/archives/C012X796B4L).

## Lisens

Fra og med 0.1.1 bruker biblioteket og testpakken [MIT](LICENSE.md).
SQL-migreringene beholder [Apache 2.0](licenses/Apache-2.0.txt).
Se [NOTICE](NOTICE) for opphav og tilpasninger.
[Versjon 0.1.0](https://github.com/navikt/esyfo-workers/blob/v0.1.0/LICENSE)
ble utgitt under Apache 2.0.
