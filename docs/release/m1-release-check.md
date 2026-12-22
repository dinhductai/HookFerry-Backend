# Milestone 1 release check

Recorded on 22 Dec 2026 (M1-12), on one machine: Windows 11, 8 CPUs, Docker Desktop with Engine 28.3.0, Compose 2.38.1 and 7.7 GiB for Docker. The numbers are measurements of these runs, not guarantees.

## No accepted webhook is lost

```bash
python deploy/verify/verify_stack.py run --frontend ../HookFerry-Frontend --phases crash
```

The check sends 8 webhooks a second through the edge. Meanwhile it kills Ingestion, Delivery and RabbitMQ in turn with `SIGKILL`, keeps each down for at least 5 s, and starts it again. It goes on until at least 1,000 are accepted. The destination takes 300 ms to answer, so that killing Delivery interrupts deliveries.

| Run `20261222t114022-1cc13a` | Result |
| --- | --- |
| Sent | 1,187 in 157 s |
| Accepted (`200` with an event ID) | 1,004 |
| Refused while a service was down | 183: 159 with `502`, 24 with `504` |
| Accepted, but missing from Ingestion's database | **0** |
| Accepted, but without a `SUCCEEDED` run | **0** |
| Accepted, but not received by the destination with the body sent | **0** |
| Deliveries cut off by killing Delivery, then made again | 4 |
| Received more than once | 4 |
| Everything delivered after the last webhook was sent | 4 s |

- **Delivery is at least once.** The four repeats fit the four interrupted deliveries: the destination had received the webhook, but Delivery was killed before it recorded the answer.
- **A refused webhook is the sender's to repeat.** Most providers do so after a `502` or `504`. After a `504`, Ingestion may have stored the webhook anyway, and the repeat is then a second event.
- An earlier run without the 300 ms delay (`20261222t112145-5c6723`) accepted 1,001 and lost none, but interrupted no delivery. The delay and check K5 were added because of it.
- **Not covered:** losing a disk or a volume, killing PostgreSQL, and a crash of the whole machine.

## Memory per profile

Measured with `docker stats`. Every stack check run records it (`OBSERVE memory`).

| Profile | Containers | Total | Largest |
| --- | --- | --- | --- |
| `app`, idle | 12 | 1,730 MiB | Keycloak 532, Delivery 247, Management 235, Ingestion 231, BFF 214, PostgreSQL 143, RabbitMQ 97 |
| `app`, after the crash check | 12 | 1,798 MiB | Keycloak 539, Delivery 273, Ingestion 256 |
| `app` and `observability` | 16 | 2,202 MiB | Grafana 222, Loki 60, Alloy 55, Prometheus 37, beside `app` |
| `app` and `discovery` | 14 | 2,385 MiB | Eureka 238 and a second Management 257, beside `app` |

- The totals leave out the test destination (83 to 135 MiB), which an installation does not run.
- The last two were measured shortly after the profile started, with a few webhooks. Prometheus and Loki grow with the data they keep; each has a 256 MiB limit.
- Limits are in the [README](../../README.md#memory).

## Operations completeness

| Requirement | State |
| --- | --- |
| FR-35, event list | Receive time, endpoint, run state, attempts, last status and latency, newest first, 50 a page. Event type and delivery ID come with GitHub endpoints (M3); generic webhooks have neither |
| FR-37, event detail | Body raw or indented, copy and download; headers with sensitive values masked; every run and attempt in time order |

## Accepted limits

- **TD-47:** through the edge, a header line without a colon is stored as a header with an empty value. Accepted: stock Nginx cannot refuse it, and nothing else about the webhook changes.
- **TD-48:** Dependabot does propose an update when an image is rebuilt under the same tag, seen on 7 Dec 2026 for RabbitMQ (pull request 26).
- **TD-49:** the [install guide](../install.md#1-before-you-start) checks the edge subnet before the first start.
