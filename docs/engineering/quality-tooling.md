# Quality tooling

Proposed on 28 Nov 2026 and approved for S1 on 29 Nov 2026. Versions were checked on Maven Central and GitHub on those dates.

| Tool | Status |
| --- | --- |
| Spotless with Palantir Java Format | Active since S1 |
| GitHub Actions build | Active since S1; first run after the owner approves a push |
| Awaitility | Pending approval, needed from S6 |
| Dependabot for GitHub Actions | Active since S10 (`.github/dependabot.yml`) |

## Formatting: Spotless with Palantir Java Format

One automatic Java style, enforced in CI, removes style discussion from reviews. Palantir Java Format (4-space indentation, 120 columns) reads like most Spring code. It is configured in the parent `pom.xml`:

```xml
<plugin>
  <groupId>com.diffplug.spotless</groupId>
  <artifactId>spotless-maven-plugin</artifactId>
  <version>${spotless-maven-plugin.version}</version>  <!-- 3.12.0 -->
  <configuration>
    <java>
      <palantirJavaFormat>
        <version>${palantir-java-format.version}</version>  <!-- 2.103.0 -->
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

`.github/workflows/ci.yml` runs `./mvnw verify` on every pull request and every push to `main`:

- `verify` runs the unit tests, the integration tests (Testcontainers uses the runner's Docker, from S2) and the Spotless check.
- The job has read-only repository permissions, does not keep the checkout token, and stops after 20 minutes. A newer run on the same branch cancels the older one.
- Actions are pinned to full commit SHAs, with the release in a comment, because a tag can be moved to different code:

```yaml
- uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1
- uses: actions/setup-java@d1374f8ac74474200d16ef8ecee22c7ae7a51880 # v6.3.0
```

- Dependabot checks the actions weekly and opens one grouped pull request (`ci:` commits) that updates each SHA and its version comment. To update one by hand, resolve the new release's commit (`git ls-remote --tags https://github.com/actions/checkout.git`) and replace both the SHA and the comment. Maven dependencies are not covered; they change only through reviewed version updates.

## Build integrity

- The Maven Wrapper pins Maven 3.9.16 and its SHA-256 in `.mvn/wrapper/maven-wrapper.properties`; `mvnw` refuses a download that does not match. The SHA-256 was computed from a download whose SHA-512 matched the one Apache publishes.

## Test support, pending approval

- **Awaitility** (version 4.3.0, managed by Spring Boot 4.2.0) for bounded waits in asynchronous tests, needed from S6 (outbox relay) onwards.
