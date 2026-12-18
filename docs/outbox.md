# Outbox

## Ta i bruk skjemaet

Applikasjonen eier Flyway-historikken og skjemaet. Biblioteket migrerer aldri databasen
ved oppstart. SQL-filene ligger under `esyfo-workers/migrations` i JAR-filen for å
holde dem adskilt fra appens vanlige Flyway-lokasjon. Bruk samme PostgreSQL-skjema
og søkesti for Exposed og SQL. Tabellen heter `outbox`.

SQL-filene bruker [Apache 2.0](../licenses/Apache-2.0.txt). Se [NOTICE](../NOTICE)
for opphav og tilpasninger når du kopierer migreringene til appen.

- **Ny tabell.** Kopier [grunnskjemaet](../esyfo-workers/src/main/resources/esyfo-workers/migrations/V1__outbox.sql) og
  [utvidelsen](../esyfo-workers/src/main/resources/esyfo-workers/migrations/V2__outbox_failures.sql)
  som to nye Flyway-migreringer, i den rekkefølgen. Flyway kan melde at
  `idx_outbox_terminal_retention` finnes fra før. Utvidelsen støtter også eldre
  installasjoner som mangler denne indeksen.
- **Eksisterende outbox.** Sammenlign mot grunnskjemaet, inkludert constraints,
  kolonnenavn og felt som kan være null. For den tilsvarende firetilstandsmodellen
  i Oppfølgingsplan og Meroppfølging er utvidelsen relevant. Kontroller at alle
  `payload`-verdier er JSON-objekter før den tas i bruk. Behold eksisterende migreringer.
  Planlegg validering og indeksbygging i forhold til tabellstørrelse og låsetid.
- **Overgang.** Installer skjemaet først. Sørg for at gamle lesere tåler
  `FAILED` eller stopp gamle arbeidere før nye skrivere aktiveres. La bare én
  sendesti håndtere samme logiske bestilling. La ventende og reserverte rader stå.
  En rollback til en versjon som bare forstår fire tilstander krever særskilt
  håndtering av parkerte rader. Behold radenes ID-er ved gjenoppretting.

### Flytt én meldingstype av gangen

1. Noter antall ventende, forfalte og utløpte rader per type. Sjekk
   idempotensnøkkelen mot mottakeren. Samme bestilling må få samme nøkkel
   på begge sider av overgangen.
2. For en eksisterende JDBC- eller Spring-skrivesti kan du beholde dagens
   innlegging og kansellering i samme domenetransaksjon. Flytt eventuelt
   hele transaksjonen til Exposed senere. En separat `workerTransaction`
   inne i domeneskrivet kan gjøre bestillingen synlig før domenet er lagret.
3. Kjør migreringen og kontroller eksisterende skjema, inkludert navn på
   constraints og at gamle skrivere fortsatt kan opprette `READY`. Kjør en
   test med både en ventende og en reservert rad fra den gamle versjonen.
4. Stans gammel behandling av den valgte typen. Aktiver den nye handleren
   etter at pågående kall er ferdige eller avstemt. En aktiv reservasjon
   utløper av seg selv. Ikke nullstill tokenene under utrulling.
5. Kontroller at eldste forfalte rad blir yngre, at mottakeren ser samme
   effekt ved gjentatt levering, og at kømålingen er fersk. Ved dubletter,
   økende køalder eller uventet `FAILED`, stans ny behandling, behold radene
   og avstem mottakeren før en eventuell tilbakeføring.

## Registrer en handler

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

## Lagre bestillingen i domenetransaksjonen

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
nøkkel returnerer `DUPLICATE` og bevarer den første raden. [Hele eksempelet](../example/src/main/kotlin/example/Orders.kt)
viser både domeneskrivet og hva som skjer ved gjentatte HTTP-kall.

## Håndter gjentatt levering

**Samme bestilling kan bli levert flere ganger.** En pod kan forsvinne etter at
mottakeren har bekreftet, før databasen har fått kvitteringen. Send `message.id`
som stabil idempotensnøkkel. Mottakeren må huske nøkkelen sammen med effekten.
En ny reservasjon får et nytt token, så tokenet er uegnet som idempotensnøkkel.

Avklar retry, parkering og lagringstid før utrulling.
Bruk [driftsveiledningen](drift.md) til å sette opp alarmer, dashboard,
livstegn og gjenoppretting. Sett reelle tidsgrenser på klienter og pool.
Blokkerende I/O kan fortsette etter at en korutine er avbrutt.

## Hva som blir lagret

`NewMessage` har en stabil UUID, en `MessageType`, en `dedupKey`, en `externalRef`,
et valgfritt forfall og et lite JSON-objekt. Manglende forfall betyr tidspunktet for
innlegging i databasen. Type og nøkkel identifiserer én bestilling. `INSERTED` betyr
at transaksjonen satte inn en rad. `DUPLICATE` lar den opprinnelige raden stå urørt.
En ny bestilling etter avbestilling trenger en ny generasjon i nøkkelen.

Bruk ugjennomsiktige referanser. Hent oppdatert domenetilstand ved behandling.
Hold personidenter, helseopplysninger, dokumenter og fritekst ute av køen, loggene
og metrikkene. Også en UUID kan knyttes til en person. Appen velger lagringstid.

## Behandling

Hver meldingstype har en egen løkke per pod. Den reserverer forfalte rader og
utløpte reservasjoner med `FOR UPDATE SKIP LOCKED`. Radene sorteres etter
`available_at`, `created_at` og `uuid`. En type uten registrert handler blir liggende.
Hold navnene stabile mellom versjoner.

Før handleren starter, er transaksjonen avsluttet. Kall mottakeren med
`message.id` eller en annen stabil nøkkel. Vent på bekreftelse og overhold
tidsbudsjettet. Bruk ett selvstendig oppdrag per ekstern effekt som skal kunne
prøves på nytt. En ny reservasjon får nytt token. Kvittering, utsettelse og feil
oppdaterer bare raden med den aktuelle kombinasjonen av ID, type, status,
feilteller og token. Utløp åpner for overtakelse. En sen kvittering kan fortsatt
godtas frem til en annen pod overtar.

| Handlerens resultat | Endring |
| --- | --- |
| `Outcome.Sent` | `SENT` når mottakeren har bekreftet |
| `Outcome.Cancelled(Reason("SUPERSEDED"))` | `CANCELLED` med årsak |
| `Outcome.Deferred(until)` | `READY` ved fremtidig tidspunkt, sammenhengende feil nullstilles |
| `Outcome.Retry` | Nytt forsøk med økende ventetid eller `FAILED` ved grensen |
| `Outcome.Failed(Reason("INVALID_REQUEST"))` | `FAILED` med en fast teknisk kode |

Vanlige unntak fra handleren, lokal timeout og en kansellert avhengighet gir
retry. Det samme gjelder en utsettelse som allerede er utløpt når den skal
lagres. Ved kansellering av selve jobben avbrytes arbeidet. Et trådavbrudd
avslutter runden og lar uavklarte reservasjoner stå. Uavklart status ved feil i den avsluttende
transaksjonen får stå til neste reservasjon. En tapt reservasjon gir `CLAIM_LOST`.
Først etter en lagret teknisk feil økes `failure_count`. En rad som aldri
startet, bruker ikke opp forsøk. Vedvarende feil før oppdatering kan derfor kreve
manuell oppfølging selv om feiltelleren er lav.

Standard `RetryPolicy` parkerer etter ti registrerte tekniske feil. Første
ventetid er ett minutt, deretter dobles den opp til én time. Hver ventetid
reduseres med tilfeldig inntil 20 prosent. Velg en grense som passer
mottakeren, og ha alarm for parkerte rader før aktivering. Ved et kall uten
sikker deduplisering bør handleren returnere en permanent feil for uklare utfall
og sørge for avstemming. Et krasj kan fremdeles gi en ny sending.

## Kansellering og sletting

`cancelPending(type, externalRef, reason)` avbestiller bare `READY` i appens
transaksjon. En handler må sjekke at en påbegynt utsending fortsatt er relevant.
API-et lover ingen streng rekkefølge per objekt ved retry, parallelle podder
eller overtakelse. Bruk revisjonskontroll eller blokkering per domenenøkkel
der rekkefølgen betyr noe.

Sletting er av som standard. Med `retention` på en registrering sletter
`outboxWorkers` høyst 500 ferdigbehandlede rader per type, pod og time som
standard. `SENT` og `CANCELLED` regnes fra `completed_at`. `FAILED` slettes
aldri automatisk. Manuell kjøring kan bruke `deleteCompleted` i en
transaksjon. Når en rad er slettet, er også den unike nøkkelen frigjort.
Velg et vindu som dekker reelle behov for replay og deduplisering.
