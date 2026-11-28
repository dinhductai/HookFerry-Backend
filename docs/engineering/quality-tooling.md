# Quality tooling (proposed, not active yet)

Proposed on 28 Nov 2026, to be activated in S1 once the owner approves. Versions were checked on Maven Central and GitHub on 28 Nov 2026. Nothing below is installed yet.

## Formatting: Spotless with Palantir Java Format

One automatic Java style, enforced in CI, removes style discussion from reviews. Palantir Java Format (4-space indentation, 120 columns) reads like most Spring code. It is added to the parent `pom.xml` in S1:

```xml
<plugin>
  <groupId>com.diffplug.spotless</groupId>
  <artifactId>spotless-maven-plugin</artifactId>
  <version>3.12.0</version>
  <configuration>
    <java>
      <palantirJavaFormat>
        <version>2.103.0</version>
      </palantirJavaFormat>
      <importOrder/>
      <removeUnusedImports/>
      <formatAnnotations/>
    </java>
  </configuration>
  <executions>
    <execution>
      <goals>
        <goal>check</goal>
      </goals>
      <phase>verify</phase>
    </execution>
  </executions>
</plugin>
```

- `./mvnw spotless:apply` formats the code; `./mvnw verify` fails on unformatted code.
- Spotless downloads its formatter jars at build time. Nothing is added to the services' runtime classpath.
- Alternatives considered: google-java-format (2-space indentation, less common in Spring code); Checkstyle (redundant next to a formatter for one developer).

## Basic CI: GitHub Actions

`.github/workflows/ci.yml`, added in S1 and first run after the owner approves a push:

```yaml
name: CI
on:
  push:
    branches: [main]
  pull_request:
permissions:
  contents: read
concurrency:
  group: ci-${{ github.ref }}
  cancel-in-progress: true
jobs:
  build:
    runs-on: ubuntu-24.04
    timeout-minutes: 20
    steps:
      - uses: actions/checkout@v7
      - uses: actions/setup-java@v6
        with:
          distribution: temurin
          java-version: '21'
          cache: maven
      - run: ./mvnw --batch-mode --no-transfer-progress verify
```

- `verify` runs unit tests, integration tests (Testcontainers uses the runner's Docker) and the Spotless check.
- Actions are pinned to major tags for now. Pinning to commit SHAs and enabling Dependabot are proposed for M4.

## Test support, pending approval

- **Awaitility** (version 4.3.0, managed by Spring Boot 4.2.0) for bounded waits in asynchronous tests, needed from S6 (outbox relay) onwards.
