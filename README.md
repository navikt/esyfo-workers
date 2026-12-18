# esyfo-workers

Bakgrunnsjobber for Ktor DI, Exposed JDBC og PostgreSQL. Alle poddene kan hente
arbeid fra den samme tabellen. En jobb henter et begrenset antall rader, frigjør
databaseforbindelsen og behandler dem. Hvis en pod faller ut, kan en annen overta.

| Jeg vil … | Start her |
| --- | --- |
| kjøre en jobb med fast pause i hver pod | [BackgroundWorker](docs/egne-tabeller.md#fast-pause-mellom-kjøringer) |
| fordele rader i en eksisterende tabell mellom podder | [LeaseWorker og claimRows](docs/egne-tabeller.md#reserver-fra-en-domenetabell) |
| lagre en bestilling sammen med en domeneendring og sende senere | [Outbox](#ta-i-bruk-outbox) |
| flytte en eksisterende outbox | [Migrering og overgang](docs/outbox.md#ta-i-bruk-skjemaet) |

## Kjør eksempelet

Med JDK 21 og Docker kan du kjøre [eksempelappen](example/src/main/kotlin/example/Orders.kt)
fra roten av repoet.

```sh
./gradlew stage
./gradlew -p example run
```

Eksempelet starter en midlertidig PostgreSQL, sender to like HTTP-kall gjennom Ktors
testserver og kontrollerer at mottakeren har én kvittering. En vellykket kjøring
skriver `Two requests, one durable order, one receipt.` etter Prometheus-målingene.
Bruk [full verifikasjon](docs/utgivelse.md) for tester, alarmer og publiseringskontroll.

## Installer i appen

Biblioteket er bygd for Java 21. Vi tester på Java 21 og 25 med PostgreSQL 17 og 18.
Se [versjonskatalogen](gradle/libs.versions.toml) for Kotlin, Ktor og Exposed.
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

Legg deretter til avhengighetene i `build.gradle.kts`. Testpakken er valgfri.

```kotlin
dependencies {
    implementation("no.nav.esyfo.workers:esyfo-workers:0.1.0")
    testImplementation("no.nav.esyfo.workers:esyfo-workers-testkit:0.1.0")
}
```

Appen eier PostgreSQL-driver, pool, migreringer, klienter, loggoppsett og
beslutningen om en bestilling fremdeles er relevant. Testcontainers og Flyway
følger bare med testpakken.

## Ta i bruk outbox

### 1. Opprett tabellen

Kopier [V1](esyfo-workers/src/main/resources/esyfo-workers/migrations/V1__outbox.sql)
og [V2](esyfo-workers/src/main/resources/esyfo-workers/migrations/V2__outbox_failures.sql)
til appens Flyway-katalog med de neste ledige versjonene. Har du allerede en
`outbox`, følg [overgangsveiledningen](docs/outbox.md). Biblioteket endrer aldri
skjemaet ved oppstart.

### 2. Registrer handleren

Eksempelet forutsetter at appens `Database` og `MeterRegistry` allerede er
registrert i Ktor DI. Appen leverer `deliver`, som skal vente på mottakerens
bekreftelse og bruke den oppgitte tidsfristen på klientkallet.

```kotlin
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import no.nav.esyfo.workers.outbox.*
import no.nav.esyfo.workers.startWorkers
import no.nav.esyfo.workers.workers
import java.util.UUID
import kotlin.time.Duration

val orderCreated = MessageType("ORDER_CREATED")

fun Application.orderWorkers(deliver: suspend (UUID, String, Duration) -> Unit) {
    val handler = OutboxHandler { message, budget ->
        deliver(message.id, message.externalRef, budget)
        Outcome.Sent
    }
    dependencies {
        workers {
            outboxWorkers(OutboxRegistration(orderCreated, handler))
        }
    }
    val group = startWorkers()
    // Koble group.isAlive() til appens livstegn.
}
```

Kall `startWorkers()` én gang etter migrering. Registrer klienter og pool før
gruppen så Ktor DI lukker jobbene først. Har appen flere databaser, kan du angi
`outboxWorkers(database = ordersDb, metrics = registry, registrations = listOf(...))`.
Du kan kombinere listen med andre jobber i samme `workers`-blokk.

### 3. Lagre bestillingen i domenetransaksjonen

```kotlin
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

fun JdbcTransaction.queueOrder(orderId: UUID): EnqueueResult =
    enqueueOutboxMessage(
        NewMessage(
            type = orderCreated,
            dedupKey = orderId.toString(),
            externalRef = orderId.toString(),
        ),
    )
```

Kall `queueOrder(order.id)` i samme Exposed-transaksjon som lagrer ordren.
Ved rollback forsvinner begge endringene. En ny innlegging med samme type og
nøkkel returnerer `DUPLICATE` og bevarer den første raden. [Hele eksempelet](example/src/main/kotlin/example/Orders.kt)
viser både domeneskrivet og hva som skjer ved gjentatte HTTP-kall.

### 4. Håndter gjentatt levering

**Samme bestilling kan bli levert flere ganger.** En pod kan forsvinne etter at
mottakeren har bekreftet, før databasen har fått kvitteringen. Send `message.id`
som stabil idempotensnøkkel. Mottakeren må huske nøkkelen sammen med effekten.
En ny reservasjon får et nytt token, så tokenet er uegnet som idempotensnøkkel.

Avklar [retry, parkering og lagringstid](docs/outbox.md) før utrulling.
Bruk [driftsveiledningen](docs/drift.md) til å sette opp alarmer, dashboard,
livstegn og gjenoppretting. Sett reelle tidsgrenser på klienter og pool.
Blokkerende I/O kan fortsette etter at en korutine er avbrutt.

## Utvikling og drift

- [Egne tabeller, tidsbudsjett og kontrakttester](docs/egne-tabeller.md)
- [Outbox, utfall og migrering](docs/outbox.md)
- [Målinger og tiltak ved feil](docs/drift.md)
- [Bygg, verifikasjon og utgivelse](docs/utgivelse.md)

Forvaltes av Team eSyfo. Lisens [Apache 2.0](LICENSE). Se [NOTICE](NOTICE).
