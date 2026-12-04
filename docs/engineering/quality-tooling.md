# Quality tooling

Proposed on 28 Nov 2026 and approved for S1 on 29 Nov 2026. Versions were checked on Maven Central and GitHub on those dates.

| Tool | Status |
| --- | --- |
| Spotless with Palantir Java Format | Active since S1 |
| GitHub Actions build | Active since S1; first run after the owner approves a push |
| Awaitility | Pending approval, needed from S6 |
| Dependabot for GitHub Actions | Active since S10 (`.github/dependabot.yml`) |
| Stack verification (`deploy/verify/`, Python 3.10+, standard library only) | Active since S14; CI job `stack` ([ADR 0006](../adr/0006-verify-the-container-stack-in-ci-with-a-committed-script.md)) |
| Dependabot for the Docker and Compose image pins | Active since S14 |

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

`.github/workflows/ci.yml` runs three jobs, side by side, on every pull request and every push to `main`. The first, `build`, runs `./mvnw verify`:

- `verify` runs the unit tests, the integration tests (Testcontainers uses the runner's Docker, from S2) and the Spotless check.
- The job has read-only repository permissions, does not keep the checkout token, and stops after 20 minutes. A newer run on the same branch cancels the older one.
- Actions are pinned to full commit SHAs, with the release in a comment, because a tag can be moved to different code:

```yaml
- uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1
- uses: actions/setup-java@d1374f8ac74474200d16ef8ecee22c7ae7a51880 # v6.3.0
```

- Dependabot checks the actions weekly and opens one grouped pull request (`ci:` commits) that updates each SHA and its version comment. To update one by hand, resolve the new release's commit (`git ls-remote --tags https://github.com/actions/checkout.git`) and replace both the SHA and the comment. Maven dependencies are not covered; they change only through reviewed version updates.

## The stack job: `deploy/verify/`

The second job, `stack`, builds every image and runs the whole stack on the runner (ubuntu-24.04), in a disposable Compose project, through `deploy/verify/verify_stack.py`. [`docs/walking-skeleton.md`](../walking-skeleton.md) describes what a run checks, and how to run it locally; [ADR 0006](../adr/0006-verify-the-container-stack-in-ci-with-a-committed-script.md) records why.

- Read-only permissions, no secret, no registry login, no push, and a 45-minute limit. Both checkouts drop their token.
- The run removes what it created, also when its step is cancelled: it ignores the SIGINT and SIGTERM a cancelled step sends while it cleans up. The run's step has its own 35-minute limit, so the last step still reports anything left. The hosted runner is discarded after the job.
- HookFerry-Frontend is checked out at the full SHA in `deploy/verify/frontend-revision`. Moving it is a reviewed change of that file.
- The runner's own `python3` (3.12) runs the script's unit tests, then `verify_stack.py pins`. No Python package is installed.
- A third job, `python-minimum`, runs the unit tests and `pins` on the script's minimum, Python 3.10: the system `python3` of the ubuntu-22.04 runner. It fails if that is not 3.10. GitHub deprecated that runner on 17 Sep 2026 and stops supporting it on 17 Apr 2027 (TD-56).
- Before the run, the job creates a volume, a stopped container and a network the run must leave alone. A preflight on that network's subnet must refuse (exit 2). After the run, even a failed one, the job checks they are unchanged and that nothing labelled for the run is left.
- It checks the files and API answers the dashboard is built from, not how a browser renders them.

## Image pins and Dependabot

Every image is pinned as `name:tag@sha256:<digest>`, the multi-platform index digest. That holds for the Compose files, the three Dockerfiles and, by digest only, the Testcontainers images in `TestDatabase` and `TestBroker`. `python deploy/verify/verify_stack.py pins` (also in CI) fails when:
- an image reference is not pinned that way;
- the three services' Dockerfiles use different JDK or JRE pins;
- a Testcontainers digest differs from Compose's for the same image;
- an image in any Java test source has no digest, or is named by a plain string (`new GenericContainer<>("…")`, `.withImage("…")`) instead of a `DockerImageName.parse` constant pinned by digest;
- `deploy/verify/frontend-revision` is not a full commit SHA.

`.github/dependabot.yml` adds two weekly entries, each opening one grouped pull request with `build:` commits:
- `docker`, for the three Dockerfiles. It ignores new Temurin majors.
- `docker-compose`, for `deploy/`. It ignores new PostgreSQL and RabbitMQ majors, WireMock majors, and Nginx minors and majors: an odd Nginx minor is a mainline release, and a new stable branch is taken by hand.

Dependabot does not read the Java tests. Its Compose pull request therefore fails `pins` until the same pull request updates `TestDatabase` or `TestBroker`, by hand. Nothing is merged automatically.

**Not yet confirmed.** Each point is settled by the first pull requests, or by the Dependabot job log (**Insights → Dependency graph → Dependabot**). TD-48 stays mitigated until then.
- **Rebuilt tags.** GitHub's documentation does not say whether a digest-only change, the same tag rebuilt, gets a pull request. Dependabot's source (`digest_requirement_up_to_date?` in `docker/lib/dependabot/docker/update_checker.rb`) compares the pinned digest with the tag's current one, so one is expected. Yet the first run on `main` (4 Dec 2026, 17:05 UTC) opened none for RabbitMQ, whose tag had moved to `sha256:74a59d95…` (below). The job log, not yet read, says why.
- **`docker-compose.dev.yml`.** The documentation does not list which Compose file names are read. WireMock is pinned only there.
- **Tag suffixes.** How `21.0.13.1_2-jdk-alpine` or `4.4.1-management-alpine` are parsed into versions is not documented. The `ignore` rules are adjusted if the first pull requests show a mis-parse.

**Confirmed** by the first run on `main` (4 Dec 2026): Dependabot accepts `directories` with `docker`. The job, named `docker in /delivery-service, /ingestion-service, /management-service`, succeeded.

**Reviewing an image update:**
1. Read the upstream change: the official-images commit and the release notes.
2. Confirm that the new index still has `linux/amd64` and `linux/arm64`: `docker buildx imagetools inspect <name>:<tag>@<digest>`.
3. For PostgreSQL or RabbitMQ, check that an existing volume still works. S14 did this for RabbitMQ, as described below.
4. Merge only when `pins`, the `build` job and the `stack` job pass.

**RabbitMQ, 4 Dec 2026 (S14).** The pin moved from `sha256:ad4bab5e…` (built 24 Nov) to `sha256:e5912b73…` (built 1–2 Dec).
- Both are RabbitMQ 4.4.1 on Erlang/OTP 29.1.3 and Alpine 3.24.4, with identical Dockerfile commands and configuration.
- The rebuild changed OpenSSL from 3.5.9 to 3.5.10, a patch release.
- **Volume check.** In a disposable project, a broker on the old digest created a durable classic queue and a persistent message, and stopped cleanly. The new digest, started on the same volume with the same hostname, kept the user, the virtual host, the queue and the same message: same body, message ID and delivery mode 2.
- **The tag moved again** on 4 Dec, to index `sha256:74a59d95…`. That index differs only in a rebuilt `linux/riscv64` image. Every other platform's manifest, amd64 and arm64 included, is byte-identical to `e5912b73…`. The reviewed digest is pinned. Dependabot was expected to propose the new index; its first run did not.

The Dockerfiles' `# syntax=docker/dockerfile:1` line is not pinned: BuildKit fetches that frontend image by its moving tag (TD-55).

## Build integrity

- The Maven Wrapper pins Maven 3.9.16 and its SHA-256 in `.mvn/wrapper/maven-wrapper.properties`; `mvnw` refuses a download that does not match. The SHA-256 was computed from a download whose SHA-512 matched the one Apache publishes.

## Test support, pending approval

- **Awaitility** (version 4.3.0, managed by Spring Boot 4.2.0) for bounded waits in asynchronous tests, needed from S6 (outbox relay) onwards.
