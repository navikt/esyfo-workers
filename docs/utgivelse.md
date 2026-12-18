# Bygg og utgivelse

Begge modulene utgis med samme versjon under `no.nav.esyfo.workers`.
[Gradle-egenskapene](../gradle.properties) er fasit for versjonen.
Kjør kommandoene fra roten av prosjektet med JDK 21, Docker, Bash og Python 3.
Gradle kan hente manglende Java-verktøykjeder. Ved Rancher Desktop på macOS
velger verifikasjonsskriptet den lokale socketen hvis standardplasseringen mangler.

## Kontroller en endring

```sh
./scripts/verify.sh
WORKERS_POSTGRES_IMAGE=postgres:18-alpine ./scripts/verify.sh -PtestJavaVersion=25
```

Hver kjøring bygger begge modulene, kjører ktlint og testene, og legger
Maven-filene i `build/repository`. Eksempelappen har et eget Gradle-bygg
og henter begge modulene derfra. Til slutt valideres PromQL, alarmene og en
lokal prøvepublisering. JAR, kildearkiv, POM og Gradle-metadata må være
byte for byte like før og etter prøvepubliseringen.

For raskere tilbakemelding kan du kjøre `./gradlew :esyfo-workers:test --tests '*LeaseWorkerTest'`,
`./ops/check.sh` eller `./gradlew ktlintFormat`. Kjør `./gradlew -p example ktlintFormat`
for eksempelappen. [CI](../.github/workflows/verify.yaml) tester begge kombinasjonene.

## Prøv en lokal versjon i en annen app

Kjør `./gradlew clean stage` her. I en app som ligger ved siden av dette repoet,
kan du midlertidig legge dette inn i `repositories` i stedet for å hente
gruppen fra pakkespeilet. Behold speilet for `no.nav.esyfo.observability`.

```kotlin
exclusiveContent {
    forRepository { maven { url = uri("../esyfo-workers/build/repository") } }
    filter { includeGroup("no.nav.esyfo.workers") }
}
```

## Publiser fra main

1. Velg en ny versjon. Oppdater `gradle.properties`, installasjonseksempelet
   og [endringsloggen](../CHANGELOG.md). Beskriv eventuelle endringer i skjema,
   offentlige typer, standardverdier og rekkefølge for utrulling.
2. Kontroller at riktig commit på main er grønn. Start [Release](../.github/workflows/release.yaml)
   med versjonsnummeret og `dry_run` på. Kontrollen sammenligner Maven-filene fra
   begge Java-jobbene og sjekker at versjonen er ledig for begge pakker.
3. Start samme arbeidsflyt med `dry_run` av for å publisere. Den gjennomfører
   kontrollene på nytt. Det isolerte publiseringsbygget laster opp de testede
   filene til GitHub Packages uten ny kompilering.
4. Kjør `./gradlew -p example clean run -Ppublished --refresh-dependencies`.
   Med `-Ppublished` henter eksempelet begge pakkene utelukkende fra Navs speil.
   Kontroller begge koordinatene og opprett en GitHub-utgivelse med tagg
   `v<versjon>` på den verifiserte commiten.
5. Ved delvis publisering, undersøk hvilke filer som finnes i registeret.
   Bruk en ny felles versjon for en korrigert utgivelse. Unngå å erstatte
   artefakter med samme versjon, siden konsumenter kan ha dem i cache.
