# Endringslogg

## 0.1.0

- Bakgrunnsjobber med Ktor DI, livstegn, avgrenset stopp og Micrometer.
- Exposed-støtte for reservasjoner med token på egne tabeller og PostgreSQL-outbox.
- Teknisk retry, utsettelse, kansellering, parkering, kontrollert replay og sletting.
- Testpakke med PostgreSQL, samtidighetstester og eksempelapp.
- Fem Prometheus-alarmer og et Grafana-dashboard for kø og arbeidere.

Eksisterende outbox-tabeller med fire statuser trenger
[skjemautvidelsen](docs/outbox.md) før den nye arbeideren starter.
