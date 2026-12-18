# Drift av bakgrunnsjobber

## Koble appen til Nais

Appen eier manifestet, databasetilkoblingen og endepunktene. Biblioteket
kjører i appens prosess og trenger ingen egen Nais-ressurs.

- **Livstegn og trafikk.** Bruk `group.isAlive()` i appens `liveness`.
  La `readiness` svare på om appen kan ta imot trafikk. En utilgjengelig
  mottaker bør normalt gi utsatt levering og alarm. Omstart hjelper sjelden.
- **Stopp.** Test nedstenging ved `SIGTERM` med en aktiv handler. Beregn tid
  til eventuell `preStop`, stopp av arbeidere og lukking av pool og klienter
  innenfor poddens `terminationGracePeriodSeconds`. Se [Nais om livssyklus og helsesjekker](https://docs.nais.io/workloads/explanations/good-practices/).
- **Målinger.** Eksponer samme Prometheus-register som jobbene får fra Ktor DI.
  Sett `spec.prometheus.enabled` til `true` og `spec.prometheus.path` til appens
  faktiske måleendepunkt, for eksempel `/internal/metrics`. Kontroller at
  målingene dukker opp med forventet appnavn, namespace og pod i Grafana.
- **Kapasitet.** Regn på maksimal samlet bruk av databaseforbindelser under
  skalering og utrulling. Ta med andre jobber, migreringer og sikkerhetsmargin.
  Sammenlign med `SHOW max_connections` og mål ventetid i poolen.

### Hvilken database skal jobben bruke?

Bruk samme database som domeneskrivet for en transaksjonell outbox.
En eksisterende [Cloud SQL](https://docs.nais.io/persistence/cloudsql/)-app
beholder `spec.gcp.sqlInstances`. Biblioteket leser ingen tilkoblingsvariabler.

Velger appen [Nais Postgres](https://docs.nais.io/persistence/postgres/),
kobler den seg til en egen Postgres-ressurs med `spec.uses.postgres`.
Med standardrollen `admin` og uten egendefinert prefiks bruker appen
`PGJDBCURL` til migrering og `READWRITE_PGJDBCURL` til den vanlige poolen.
Bruk [Nais-veiledningen for JDBC og roller](https://docs.nais.io/persistence/postgres/how-to/use-in-workload/)
når appen setter opp sin Exposed-database. Hold tilkoblingsstrenger utenfor logger.

## Hva målingene betyr

Importer [dashboardet](../ops/dashboard.json) i Grafana og velg en Prometheus-kilde.
Still inn namespace og app. [Alarmene](../ops/alerts.rules.yaml) er eksempler.
Legg `groups` under `spec` i en [PrometheusRule](https://docs.nais.io/observability/alerting/reference/prometheusrule/)
som appen deployer. Sett `metadata.namespace` og `metadata.labels.team`.
Tilpass namespace i både spørringer og regelens `labels.namespace`, og velg
`labels.severity` etter konsekvens. Bytt ut `orders` og `ORDER_CREATED` med
appens navn og meldingstype. Legg gjerne ved `action` og `runbook_url` som
peker på konkrete tiltak for appen.

Velg grenser som passer intervaller og normal behandlingstid. Manglende
kømåling krever én regel per forventet type. [Testene](../ops/alerts.test.yaml)
viser både ferske og gamle data.

| Prometheus-serie | Bruk |
| --- | --- |
| `esyfo_worker_heartbeat_age_seconds` | Tid siden løkken startet forrige runde. Også tomme og feilende runder teller. |
| `esyfo_worker_duration_seconds_count`, `_sum`, `_max` | Antall kjøringer og tid i arbeid, uten pause mellom rundene |
| `esyfo_worker_errors_total`, `esyfo_worker_overlaps_total` | Feil i løkken og avviste samtidige lokale kjøringer |
| `esyfo_worker_batches_total` | Antall avsluttede kjøringer per stoppårsak, også ved tom kø |
| `esyfo_worker_rows_total`, `esyfo_worker_unstarted_total` | Behandlede rader per utfall og reserverte rader som ikke ble startet ved normalt avbrudd av en batch |
| `esyfo_outbox_due`, `esyfo_outbox_oldest_due_seconds` | Forfalte READY-rader og alder fra forfall |
| `esyfo_outbox_waiting`, `esyfo_outbox_oldest_waiting_seconds` | Alle READY og CLAIMED, også fremtidige bestillinger, målt fra opprettelse |
| `esyfo_outbox_expired`, `esyfo_outbox_retrying`, `esyfo_outbox_failed` | Utløpte reservasjoner, aktive rader med tidligere teknisk feil og parkerte rader |
| `esyfo_outbox_snapshot_timestamp_seconds` | Tidspunkt for siste vellykkede måling av køen |
| `esyfo_outbox_deleted_total` | Antall terminale rader slettet av automatisk opprydding |

Filtrer bort utdaterte målinger per pod og meldingstype før `max` over målinger
av den samme databasekøen. En manglende måling betyr ukjent køtilstand.
For tellere per pod summeres `rate` eller `increase`. Bruk faste jobbnavn og
meldingstyper. Hold unike nøkler og data fra brukeren utenfor metrikker og logger.

## Livstegn og logger

Bruk `group.isAlive()` i appens livstegn. Gruppen blir frisk når alle løkkene
har startet første runde. En tom kø og en runde med feil viser begge at løkken
fortsatt kjører. Vedvarende feil krever oppfølging av alarmer og logger.
Ved stopp avbrytes løkkene, og gruppen venter som standard inntil fem sekunder.
La Ktor DI lukke klienter og pool etter gruppen.

Biblioteket bruker `esyfo-logger` med tekniske jobbnavn, hendelser og feiltyper.
Vanlige returverdier som `Outcome.Retry` gir en måling. Uventede unntak fra
handleren gir hendelsen `outbox_handler_failed`. Se etter `worker_row_failed`
ved feil under behandling eller lagring, `worker_iteration_failed` når
hele runden feiler og `worker_shutdown_timeout` hvis avbruddet tar for lang tid.
Biblioteket sender ikke unntaksmelding, stacktrace eller radinnhold til
loggeren. Kontroller også appens MDC, klientlogger og SQL-logging. Detaljert
SQL-logging kan vise verdier fra databasen.

## Hvis køen vokser

1. Sjekk om kømålingene er ferske og om alle forventede handlere er registrert.
2. Skill mellom fremtidige bestillinger og forfalte rader. Se etter tapt eierskap,
   timeout, feil ved lagring eller full databasepool.
3. Ved mange ustartede rader, reduser batchstørrelsen og sjekk ventetid i poolen.
   Flere podder kan øke lasten på avhengigheten som allerede svarer tregt.
4. Ved økende `CLAIM_LOST` eller `TIMED_OUT`, kontroller tidsgrenser og
   idempotens før du endrer lease eller parallellitet. En treg ekstern effekt kan
   ha gått gjennom selv om databasen mangler kvittering.
5. En rad med `PROCESSING_FAILED` kan bli stående reservert. La den overtas
   etter utløp. Unngå å nullstille aktive tokens manuelt.

Ved `OutboxExpiredLeases` har køen hatt utløpte reservasjoner i minst ti
minutter. Også en kø uten forfalte `READY`-rader kan trenge oppfølging.
Sjekk om en aktiv handler tar over, om databasen avviser kvitteringer og
om samme type gjentatte ganger bruker opp tidsbudsjettet.

## Gjenoppta en parkert bestilling

Undersøk årsak og mottakerens faktiske tilstand. Avklar om bestillingen fremdeles
er relevant og trygg å gjenta. Denne oversikten utelater payload og domenereferanse.

```sql
SELECT uuid, message_type, failure_code, failure_count, completed_at
FROM outbox
WHERE status = 'FAILED'
ORDER BY completed_at, uuid
LIMIT 25;
```

Bruk appens tilgangsstyrte driftsrutine. Kall `requeueFailed(id, failedAt)`
i en kort Exposed-transaksjon med nøyaktig `completed_at` fra den leste
raden. Raden blir READY med samme UUID og nullstilt feilteller. Hvis operasjonen
returnerer `false`, les raden på nytt. Noen kan allerede ha håndtert den.
Følg med på utfallet. Biblioteket eksponerer ingen HTTP-rute for replay.
