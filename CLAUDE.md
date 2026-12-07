# tender: rules

Public résumé project: a payment gateway in front of the settle ledger (github.com/crowbett/settle), built to the same
bar. Every change should be recognisable Java/Spring best practice. Roadmap: `docs/roadmap.md`.

## Gate and commits
- Not scaffolded yet: the first T1 slice creates the Gradle build with the same gate as settle.
- Gate: `mise x -- ./gradlew check` (Spotless, Error Prone + NullAway at -Werror, unit, Modulith, Testcontainers).
  It must pass before every commit. Run `mise x -- ./gradlew spotlessApply` to format.
- Docker must be running for the gate. If it is down, ask the user to start Docker Desktop (it crashes when Claude
  launches it). Never reset, reinstall or prune Docker.
- Commit each green chunk with a short imperative subject, then `git push`. No Co-Authored-By or any Claude
  attribution. Review `git diff --cached` before committing.
- The repo is public: no secrets, personal emails or machine paths in commits.

## Code
- Java 25, records for DTOs/commands/views, constructor injection, package-private by default, no Lombok, no field
  injection, `Clock` for time, every package has `package-info.java` with `@NullMarked`.
- Spring Modulith modules are the top-level packages (`shared` is OPEN). Cross-module calls only via public types in a
  module's root package; `ModularityTests` must pass.
- Money is `long` minor units plus ISO currency; arithmetic uses `Math.*Exact`.
- Errors: throw a `DomainException` with a `ProblemType`; the API renders RFC 9457 problem details.
- Schema changes only via a new Flyway migration; never edit an applied one.
- Tender never reads settle's database: only its HTTP API and Kafka events, against a pinned settle image.
- Versions live in `gradle/libs.versions.toml` or come from the Spring Boot BOM; use the latest stable release
  (check Maven Central), never milestones or RCs.
- Source files stay under 1000 lines.

## Tests
- Integration tests use `@IntegrationTest` (one shared context and Postgres container); give each test its own fresh
  accounts instead of cleaning tables.
- New behaviour needs a test that fails without it; for concurrency or security guarantees, prove it by breaking the
  code once and watching the test fail.

## Docs
- README stays under ~60 lines and every claim in it must be true. Performance numbers only if measured here, with the
  hardware and method stated.
