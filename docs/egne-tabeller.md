# Arbeid i egne tabeller

Velg den minste mekanismen som dekker behovet. En jobb som leser ferske
målinger i hver pod, kan bruke en enkel løkke. En jobb som utfører nettverkskall
per rad, kan fordele radene på flere podder.

## Fast pause mellom kjøringer

```kotlin
dependencies {
    workers {
        val sampler = resolve<QueueSampler>()
        listOf(BackgroundWorker("queue-sample", 30.seconds) { sampler.sample() })
    }
}
```

Løkken starter så snart appen kaller `startWorkers()` og venter etter hver
kjøring. Den kjører på alle podder. Bare én invokasjon av samme objekt kan
være aktiv lokalt. Når en eksport eller vedlikeholdsjobb trenger én eier,
må appen sørge for koordinering. Ved korte databaseoperasjoner kan en
transaksjonsbundet advisory lock være tilstrekkelig. Hold tunge jobber i små
batcher og avbryt ved manglende fremdrift.

## Reserver fra en domenetabell

En dedikert frist krever en unik radnøkkel, en nullable UUID og en nullable
`timestamptz`. En constraint bør kreve at token og frist er satt sammen.
Lag indekser som støtter forfall, sortering og tilbakeføring av utløpte rader.

```kotlin
object Reviews : Table("reviews") {
    val id = long("id")
    val ready = bool("ready")
    val revision = integer("revision")
    val token = javaUUID("claim_token").nullable()
    val until = timestampWithTimeZone("lease_until").nullable()
    val lease = LeaseColumns(id, token, until)
    override val primaryKey = PrimaryKey(id)
}
```

Velg bare kolonnene arbeidet trenger. Nøkkelen følger alltid med.
`read` får et øyeblikksbilde fra før reservasjonen. Det nye tokenet ligger
i `claimed.lease`. I eksempelet utfører `inspect` oppslaget utenfor
transaksjonen. En endret revisjon skal aldri godkjennes som ferdig.

```kotlin
val reviews = LeaseWorker(
    name = "reviews",
    metrics = registry,
    settings = LeaseSettings(batchSize = 20, parallelism = 2),
    claim = { limit, duration ->
        database.workerTransaction {
            claimRows(
                columns = Reviews.lease,
                limit = limit,
                lease = duration,
                projection = listOf(Reviews.revision),
                eligible = { Reviews.ready eq true },
            ) { it[Reviews.revision] }
        }
    },
) { claimed, budget ->
    inspect(claimed.lease.id, budget)
    val saved = database.workerTransaction {
        finishClaim(
            columns = Reviews.lease,
            lease = claimed.lease,
            guard = Reviews.revision eq claimed.value,
            requireUnexpired = true,
        ) { it[Reviews.ready] = false }
    }
    if (saved) RowResult.COMPLETED else RowResult.CLAIM_LOST
}
```

Legg `reviews.background(10.seconds)` i gruppen eller bruk `reviews.runOnce()`
direkte i en test. Et mislykket resultat fra `finishClaim` gir ingen rett til
å skrive avledede rader. Hvis en reservasjon er tapt, må også resten av
endringen hoppes over eller rulles tilbake. Denne regelen er viktig for en
inbox som oppretter leveranser i samme transaksjon.

Med `requireUnexpired = true` låses raden før fristen kontrolleres. En ventetid
på låsen kan dermed gjøre at fullføring returnerer `false`. Standardvalget
godtar sen fullføring inntil en ny reservasjon erstatter tokenet. Begge
varianter beskytter skrivingen i PostgreSQL. Ved eksterne kall trenger
mottakeren i tillegg en stabil idempotensnøkkel.

Kjør blokkerende databasearbeid på en I/O-dispatcher. `database.workerTransaction`
flytter arbeidet dit og åpner en kort transaksjon med `READ_COMMITTED`,
ett forsøk og ti sekunders frist per spørring som standard. Bruk en
egen transaksjon for reservasjonen, avslutt den, gjør nettverkskallet
og lagre utfallet i en ny transaksjon.

## Tilpass tidskolonnene

- `LeaseColumns(id, token, until)` bruker Exposed Java Time med
  `OffsetDateTime?`. Ved fullføring settes token og frist til null.
- `LeaseColumns.dedicated(id, token, until) { it.toInstant().toKotlinInstant() }`
  er et alternativ for en nullable tidskolonne med Kotlin Instant.
- `LeaseColumns.scheduled(id, token, nextCheckAt) { it }` bruker samme
  `OffsetDateTime`-kolonne til forfall og lease. Bruk
  `eligible = { now -> nextCheckAt lessEq now }`. Oppgi alltid neste forfall i
  `finishClaim`. For nullable frist kan appen også sette den til null.
- Ved egne tilstander må `eligible` inkludere både nye og utløpte aktive
  rader. Velg aktiv status i `onClaim`, og kontroller den i `guard` ved fullføring.
  Bruk `columns.owns(lease)` sammen med domeneregler for mellomliggende oppdateringer.
  Hvis hvert påbegynte forsøk skal telles, gjør en slik betinget oppdatering rett
  før arbeidet starter. Antall reservasjoner er et annet mål.

For sammensatte nøkler, joins eller særskilt låserekkefølge kan appen selv
implementere `claim` og `process` i `LeaseWorker`. Lever ferdig committede
`Claimed`-objekter. Velg et nytt `ClaimToken.fresh()` ved hver reservasjon og
kontroller eierskap ved alle senere endringer. Returner en `RowResult` først
etter at appen har lagret resultatet. Generisk `LeaseWorker` skriver ingen
domenetilstand eller retry på vegne av appen.

## Tidsbudsjett og last

| Innstilling | Standard | Hva den styrer |
| --- | --- | --- |
| `batchSize` | 25 | Øvre grense i spørringen |
| `parallelism` | 1 | Antall rader som kan behandles samtidig i én gruppe |
| `lease` | 5 min | Når en annen pod kan overta |
| `startFraction` | 0,8 | Siste tidspunkt for å starte en ny rad i batchen |
| `commitReserve` | Opptil 5 s | Tid som holdes av til å lagre resultatet |
| `maxConsecutiveFailures` | 3 | Stopp etter sammenhengende feil |
| `maxBatches` | 1 | Maksimalt antall hentinger per kjøring |
| `runBudget` | Samme som lease | Samlet budsjett for kjøringen |

Tiden regnes fra før reservasjonen, med monoton klokke i prosessen og
databasetid for forfall. Arbeideren bruker også radens utløpstid sammen med
JVM-klokken. Hold klokkene synkronisert. Standard reserve er minste verdi av
fem sekunder, en femdel av leasen og en femdel av kjørebudsjettet. Handleren
må respektere budsjettet, også ved HTTP-kall, Kafka-ACK og kø i poolen.

Ved parallell behandling venter arbeideren på alle i en gruppe før den
starter neste. Feilgrensen evalueres i reservasjonsrekkefølge. Allerede
påbegynt arbeid kan fullføres. Regn på samlet last for alle meldingstyper
og maksimalt antall podder. Fire podder med to aktive typer og parallellitet
tre kan gi 24 samtidige handlere.

En full batch med bare feil stopper videre henting. `isFailure` kan
tilpasses for en egen worker. Ved oppbrukt tidsbudsjett blir ustartede
reservasjoner normalt stående til utløp. Outbox har valgfri
`releaseUnstarted = true` for å frigi akkurat disse radene med tokenkontroll.
Det skjer ikke ved avbrudd eller stopp på grunn av sammenhengende feil.

## Test egne adaptere

Testpakken tilbyr `PostgresFixture(installOutbox = false)` for egne tabeller.
Bruk `verifyDisjointClaims` for å vise at en annen sesjon kan ta ledige rader
mens første sesjon holder låser, og `verifyLeaseRecovery` for å kontrollere
overtakelse og foreldede resultater. Bruk ekte PostgreSQL. Se
[testen med to tidsmodeller](../esyfo-workers/src/test/kotlin/no/nav/esyfo/workers/CustomTableTest.kt)
og [samtidighetstestene for outbox](../esyfo-workers/src/test/kotlin/no/nav/esyfo/workers/OutboxTest.kt).
