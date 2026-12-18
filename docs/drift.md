# Drift av bakgrunnsjobber

## Hva målingene betyr

Importer [dashboardet](../ops/dashboard.json) i Grafana og velg en Prometheus-kilde.
Still inn namespace og app. Tilpass [alarmene](../ops/alerts.rules.yaml) med reelt
appnavn i stedet for `orders` og egen meldingstype i stedet for `ORDER_CREATED`.
Legg `groups` under `spec` i appens PrometheusRule. Velg grenser som passer
intervaller og normal behandlingstid. Manglende kømåling krever én regel per
forventet type. [Testene](../ops/alerts.test.yaml) viser både ferske og gamle data.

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
