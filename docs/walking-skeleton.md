# Walking skeleton: the end-to-end demonstration (S14)

This runbook shows the walking skeleton end to end, as the S14 task card asks: one webhook goes through all 15 steps, from the edge to the destination and back into the dashboard, and durable acceptance holds across outages. It can be followed by hand, or run as one command. The last sections record what was verified, where, and what was not.

**What it shows:**
- A webhook is accepted durably: the 200 comes only after the event and its outbox record are committed.
- It is published through the outbox, consumed once per Broker Message ID, delivered, and shown in Operations.
- Accepted webhooks survive RabbitMQ, Delivery, Management and a killed Ingestion, and are delivered once the part is back.
- Delivery is **at least once**, never exactly once: a provider's retry, or a redelivery after a crash, can deliver an event again.

**What it does not show:** replay (M2), TLS or anything public (M1-8). The dashboard needs a sign-in (M1-3) and the role `hookferry-admin` (M1-4), but without TLS: keep every port on `127.0.0.1`.

## 1. Prerequisites

- Docker Engine 25 or later with Compose 2.23.1 or later; on Linux, Engine 28 or later (the README's "Run everything in containers" says why). About 4 GB of free memory for the stack.
- This machine's own Docker daemon: a Unix socket or a Windows named pipe. The script refuses a `DOCKER_HOST` or context that points elsewhere (exit 3), and keeps the endpoint it checked for the whole run.
- Python 3.10 or later for the automated run. It uses the standard library only; nothing is installed. The script refuses an older Python (exit 3).
- Git Bash on Windows, for the commands by hand. PowerShell differences are noted.
- A HookFerry-Frontend checkout at the revision in `deploy/verify/frontend-revision`, beside this repository:

```bash
git clone https://github.com/dinhductai/HookFerry-Frontend.git ../HookFerry-Frontend
git -C ../HookFerry-Frontend checkout --detach "$(cat deploy/verify/frontend-revision)"
```

## 2. The automated run

From this repository's root:

```bash
python deploy/verify/verify_stack.py run --frontend ../HookFerry-Frontend --evidence ../s14-evidence
```

**What it does:**
1. Refuses before creating anything when:
   - an image pin is broken;
   - the frontend checkout is at another revision or has changes;
   - one of its eight ports (32100 to 32107) or its edge subnet (`172.31.252.0/28`) is in use, or another run holds them.

   `--port-base` and `--edge-subnet` choose others, so two runs can work side by side.
2. Builds the eight images: the services, the BFF and Keycloak (M1-2) from this checkout, the Shell, Operations and Management's UI (M1-5) from the frontend checkout. Each is tagged `hookferry-<app>:verify-<run ID>`.
3. Starts them, with the `app` profile (Keycloak and Redis included since M1-4), in its own Compose project, `hookferry-verify-<run ID>`, with generated secrets. They reach Compose through a temporary env file (mode 0600) outside both checkouts, never through an argument, and are never printed.
4. Runs its phases, `--phases` choosing a subset:

| Phase | Checks |
| --- | --- |
| `infra` | B: images pinned, unprivileged, no secret inside. I: the init script, four databases (Keycloak's since M1-2) and their isolation with real passwords, RabbitMQ on new volumes, its topology, loopback ports, each container's variables |
| `auth` | A1–A6 (M1-2): `deploy/keycloak/install.sh` creates `hookferry-admin` and prints its one-time password once, which is then redacted like the other secrets; the accounts, the required password change, brute-force detection and the password policy in both realms, read from Keycloak's database; no default credentials; the same issuer through the edge, from the BFF's container and on the admin port; every `/auth` path but the realm's and the resources' refused by the edge; the admin console on its loopback port. A second run of the script changes nothing. A8 (M1-3): the script also creates the dashboard user `operator` with the role `hookferry-admin`, and sets the BFF client's secret, redirect URI, role scope and ID-token roles and the realm's SSO timeouts, at every run. R2 (M1-4): the realm's access tokens last 5 minutes, and the two service accounts' secrets are the run's, each different. L1–L8 (M1-3): `operator` signs in through the BFF and Keycloak's real form, choosing a new password; the session and CSRF cookies' flags; `/api/session`; no token in anything the BFF sends the browser; 401 without a session; sign-out refused without the CSRF header, then ending the Keycloak session too; the session kept across a restart of the BFF; Redis's password, `noeviction`, no persistence and session TTLs; the idle and absolute timeouts, with the BFF recreated at 20 s and 60 s. L10 (M1-3): the Shell's `/login` is its page, never a redirect, and the Shell's scripts call `/api/session`, the BFF's sign-in and sign-out and send the CSRF header, with no placeholder session left. R8 (M1-4, frontend pin): the Shell's scripts check the session again when the tab is shown, and Operations' scripts, followed from its remote entry, abort its requests in flight after a 401 or 403; what that code does is tested in HookFerry-Frontend. R1, R4 (M1-4): no container gets the shared internal token; Keycloak issues both service accounts a token with the public issuer, the audience `hookferry-management` and the scope `config.read`; Management's internal API, called from inside Ingestion's container, answers 401 `unauthenticated` to no token, an old-shaped token and the dashboard user's token, and 200 to each service's token for its own view. R3–R6 (M1-4, pull request B): A6 the master realm's sign-in address is the admin port, and the run completes `hookferry-admin`'s first sign-in there, choosing a new password; then, through Keycloak's admin API, creates a temporary user without the role, turns the BFF client's password grant on just long enough to get two users' tokens as the BFF's client, and shortens the access tokens to 30 s, undoing each change afterwards. R3: Delivery's query API, called from inside Ingestion's container, answers 401 to no token and to a service account's, 403 to the user without the role, and 200 to the operator's token, which names both audiences and carries the role but no `config.read`; R4: Management answers that token 403. R5: the user without the role signs in through the BFF and gets 403, with no relay line in the BFF's log. R6: with 30-second tokens, the dashboard API keeps answering, also after the first token expired, the BFF logging `tokenRefreshed: true`; after the administrator ends `operator`'s Keycloak sessions, the next request and `/api/session` answer 401. A run without this phase runs `install.sh` right after the start, so the services' secrets are set in Keycloak |
| `flow` | S1–S15: the 15 steps below, read from the stored data by event ID and Broker Message ID. T1: one correlation ID through the edge, Ingestion and Delivery. T2: the dashboard's two query routes through the edge and the BFF to Delivery, one correlation ID in the edge's and the BFF's logs (M1-1) |
| `edge` | E1–E8: the edge's routing, limits, framing, forwarding and logs, over raw sockets; since M1-3 the BFF's 401, 403 and 404 behind `/api/`, and pages sent from `localhost` and `127.0.0.1` to `hookferry.localhost` |
| `outages` | D1–D7: durable acceptance and recovery (section 6). D8: Delivery recreated at another address while the BFF keeps running; the BFF must reach it again without a restart, and the run records how long that took (M1-1). L9 (M1-3): Redis stopped, the API answers 503 and sign-in redirects with `session-store-unavailable` while a webhook is still accepted and delivered; Redis back, the old session is gone and sign-in works again. R7 (M1-4): Keycloak stopped, and a new session whose token is still valid keeps reading the dashboard API; then the three services restarted, so nothing is cached: they become healthy, the sync logs `TOKEN_UNAVAILABLE`, and a webhook is accepted and delivered; Keycloak back, both syncs succeed again |
| `retries` | RT1–RT4 (M2-1, M2-2), after `outages`, whose D7 expects every run to have succeeded, with the waits `1s,2s,20s` instead of the default. RT1: a destination that answers 503 twice and then 200 gets the webhook, `SUCCEEDED` with 3 attempts (AC-7). RT2: one that always answers 503 is tried 4 times, then `EXHAUSTED` (AC-8). RT3: Delivery is killed with SIGKILL while a run waits for its retry; the run is still `QUEUED`, and succeeds at its next attempt. RT4: five webhooks for an endpoint set to 2 requests at once and 3 attempts never have more than 2 recorded attempts in progress, and each ends `EXHAUSTED` after 3 |
| `management` | M1–M8 (M1-5), as the operator through the edge and the BFF, with the session, the CSRF token and `If-Match`. M1: the admin API answers 401 without a session, 403 `csrf-token-invalid` without the CSRF token, 428 without `If-Match`, 412 to a stale version, and 403 to a user without the role. M2: a new endpoint's token is accepted at Ingestion within 5 s (the time is recorded), and its event delivered. M3: after `rotate-token`, the new token is accepted and the old one refused with 404, each within 5 s. M4: an endpoint whose destination answers after 6 s gets more events than Delivery's four workers; disabled, its token gets 404 within 5 s, its queued runs end `CANCELLED` with `ENDPOINT_DISABLED`, shown by Delivery's query API, and the runs already sent finish; enabled, it is accepted again. M5: likewise, a destination change cancels the queued runs as `DESTINATION_CHANGED`, the runs in progress finish, and a new event reaches the new destination. M6: with both consumers' queues unbound from `hookferry.config`, a disable still reaches Ingestion through reconciliation within 75 s; bound again, a change propagates within 5 s. M7: a deleted endpoint gets 404 at Ingestion and `endpoint-not-found`; a deleted project leaves the list. M8: Management stopped, its database dropped and created again as the init script does, Management started: a new configuration epoch, an endpoint it no longer has refused at Ingestion, both replicas rebuilt from the new epoch (the phase waits for Delivery's own reconciliation too, so the persistence phase compares a settled stack) with that endpoint a tombstone at `config_version` 0, and the development seed's endpoint accepted and delivered again. Every ingest token is registered as a secret when read |
| `ssrf` | S1–S5 (M1-6), the SSRF guard. S1: with private destinations allowed, as the development file sets them, the seed's endpoint delivers. Then Management and Delivery are recreated with `HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS=false`. S2: Management refuses to save every AC-15 address (loopback, RFC 1918, `[::1]`, `fc00::/7`, `localhost`), `169.254.169.254` and `test-destination`, a name with a private Docker address, with 400 `invalid-request`, and saves none. S3: the seed's endpoint, saved while private destinations were allowed, gets an attempt that ends `BLOCKED` with `DESTINATION_BLOCKED`, and the test destination receives nothing. Both are recreated with the run's settings again. S4: a destination at `host.docker.internal` (from `extra_hosts` on Linux) is saved and its attempt is not blocked; nothing listens there, so it ends `CONNECTION_ERROR` or `TIMEOUT`; the endpoint is then deleted. S5: no backend log holds a destination the phase used, nor the test destination's address |
| `privacy` | V1–V7 (M1-7), what the stack shows, logs, ships and stores of a webhook's secrets. One webhook carries the run's markers in `Authorization`, `Cookie`, `X-Hub-Signature-256`, a header the run lists in `HOOKFERRY_MASKED_HEADERS` and a `token=` query parameter; its new endpoint's destination holds a marker in `?key=`, and the test destination answers with a `Set-Cookie` marker. V1: the event list and detail through the edge and the BFF hold no marker, and show `Bearer ***`, `***` and `token=***`. V2: the reveal answers every masked marker but the destination's, with `no-store`, and Delivery logs one line with the event and the operator and no value; without the CSRF token, and for a user without the role, 403. V3: Management's endpoint and project-list answers hold neither the destination's marker nor its path, but its host and display form. V4 is part of X2: no log but the test destination's holds a marker. V5: the static files of the three frontend images hold no generated value or marker. V6: `pg_dump` of HookFerry's three databases holds no infrastructure secret, ingest token or destination marker, and every endpoint, replica and run row holds its token and destination encrypted (`hfenc1:`, M1-8, ADR 0014); the webhooks' own header values, query strings and bodies are reported as stored on purpose (TD-73). V7: an event with markup in a header and the body is answered as `application/json` with `nosniff`, and the edge's `script-src` allows no inline script. The endpoint and its project are deleted afterwards |
| `persistence` | I12: `down` and `up` on the same volumes keep every row, compared by identifier: databases, roles, the endpoint, events with the SHA-256 of their stored bodies, outbox records, processed messages, runs and attempts, plus the broker's vhosts, users and queues. A message accepted while Delivery was stopped waits in the queue across `down` and `up`; afterwards it is consumed under the same Broker Message ID. Keycloak's realms, accounts and clients (a client secret by its SHA-256) are kept too, and the install script changes nothing (A7) |
| `crash` | K1–K5 (M1-12), only when named: 1,000 webhooks accepted while Ingestion, Delivery and RabbitMQ are killed in turn; each is stored, has a `SUCCEEDED` run and reached the destination. [Results](release/m1-release-check.md) |

5. Scans every container's log and its own output for the secrets, the token and the markers (X2, X3): the query marker in every log; the body marker and the privacy phase's markers in every log but the test destination's (V4).
   - It fails closed: a log `docker logs` cannot read, a service without any log read, or a scan that never completed before cleanup fails X2. An unread log is never counted as a clean one.
6. Removes everything carrying its label, then checks that nothing of the run is left (O2), and that every container, volume, network and image it did not create is unchanged (O1).
   - `docker compose down` acts on the whole Compose project, so it runs only when every container, volume and network in the project carries the run's label. Otherwise it is skipped and reported, and the labelled resources are removed one by one, by ID.
   - Something found by the run's name or project without its label is reported, never removed.

**Exit codes:**
- 0: every check passed.
- 1: a check failed.
- 2: refused before creating or removing anything: by preflight, or `cleanup` of a run that is still working.
- 3: an environment problem, such as an old Python or Docker.

**Timing.** A whole run took about 6 minutes (352 s and 366 s) on the machine in section 7, with the images' build cache warm. A first build takes longer.

**What stays:**
- BuildKit's cache;
- the pinned base images it pulled, reported as `OBSERVE pinned base images pulled`.

**After a crash or a killed terminal:** the run prints its cleanup command first, for example `python deploy/verify/verify_stack.py cleanup --run-id 20261204t121325-267b1d`. Ctrl+C, a failure or SIGTERM clean up by themselves; `--keep` leaves the stack running for inspection.
- The process working on a run holds an operating-system lock on `hookferry-verify-<run ID>.active` in the temporary directory, from its start to its end. `cleanup` takes the same lock first, so it refuses (exit 2, O4) a run that is still working, before it calls Docker; a second `cleanup` of the same run refuses too.
- The operating system releases the lock when the process ends, even when it is killed, so a crashed run never blocks its own cleanup. After `--keep`, the process has ended, and `cleanup` is allowed.

**`--evidence DIR`** writes `results.txt` and `results.json`, without any generated value. A file found to hold one is deleted, and the run fails (X3).

Other commands:
- `python deploy/verify/verify_stack.py pins` checks the image pins and needs no Docker.
- `python deploy/verify/verify_stack.py preflight` checks the ports and subnet and creates nothing.

## 3. Start a demonstration stack by hand

The steps need Git Bash, from this repository's root: the env file, the token and the checks below use bash.

**One ID per demonstration.** The project `hookferry-demo-<ID>`, the image tags `demo-<ID>` and the env file `deploy/.env.demo-<ID>` all carry it. So the demonstration creates and removes only what is named with it, next to an existing `hookferry` stack or another demonstration. Keep the ID that is printed: section 9 needs it.

```bash
DEMO_ID=$(date -u +%Y%m%dt%H%M%S)-$(openssl rand -hex 3); echo "demonstration $DEMO_ID"
```

**The names and two functions.** To clean up from a new shell, set `DEMO_ID` to the printed ID and run this block again. The ID is also in the env file's name: `ls deploy/.env.demo-*`.
- `demo_docker` runs Docker on the context chosen here, whatever `DOCKER_HOST` or the current context becomes later.
- It also unsets, for that one command, the shell's own values of the variables the Compose files read, and every `COMPOSE_*` variable. Compose prefers the shell's values to `--env-file`, so an exported `HOOKFERRY_WEBHOOK_PORT` or `POSTGRES_PASSWORD` would otherwise win.
- `demo` is Compose for this demonstration's project only.

```bash
DEMO_PROJECT=hookferry-demo-$DEMO_ID DEMO_TAG=demo-$DEMO_ID DEMO_ENV=deploy/.env.demo-$DEMO_ID
DEMO_PORT=32300 DEMO_NET=172.31.251    # ports 32300-32307, edge subnet 172.31.251.0/28: change them if refused
DEMO_APPS="shell operations management-ui management ingestion delivery bff keycloak"    # every image Compose runs: each gets the demo's tag
DEMO_CONTEXT=$(docker context show)
demo_docker() (
  unset DOCKER_HOST $(compgen -e | grep '^COMPOSE_') \
    $(grep -ohE '\$\{[A-Z0-9_]+' deploy/docker-compose.yml deploy/docker-compose.dev.yml | cut -c3- | sort -u)
  docker --context "$DEMO_CONTEXT" "$@"
)
demo() {
  demo_docker compose -p "$DEMO_PROJECT" --env-file "$DEMO_ENV" \
    -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml --profile app "$@"
}
# install.sh (M1-4) with the demonstration's Compose command, in the same cleaned environment as demo_docker.
demo_install() (
  unset DOCKER_HOST $(compgen -e | grep '^COMPOSE_') \
    $(grep -ohE '\$\{[A-Z0-9_]+' deploy/docker-compose.yml deploy/docker-compose.dev.yml | cut -c3- | sort -u)
  deploy/keycloak/install.sh docker --context "$DEMO_CONTEXT" compose -p "$DEMO_PROJECT" --env-file "$DEMO_ENV" \
    -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml --profile app
)
```

**Refuse, then create.** `demo_refusals` creates nothing. It prints every reason to stop and fails, so `demo_create` runs only when there is none:
- `DOCKER_HOST` is set, or the context is not this machine's daemon (a `unix://` socket or an `npipe://` pipe);
- the frontend checkout is not at the pinned revision, or has changes;
- the env file exists already;
- a container, volume or network is named with the project, or carries its Compose label;
- an image is tagged `demo-<ID>`;
- preflight refuses the ports or the subnet (`verify_stack.py preflight`, which also checks the Docker endpoint and the Docker and Compose versions).

A Docker command that fails counts as a reason to stop, never as "nothing found".

`demo_create` writes the env file with the shell's `noclobber` set, so it never overwrites one. The file is `.env.example` with every empty value generated, plus the demonstration's ports, subnet and image tags: one `HOOKFERRY_<APP>_IMAGE` for each image in `DEMO_APPS`. An image Compose runs that the list misses would get its default tag, such as `hookferry-bff:local`, and the demonstration would build over an image of that name. It is git-ignored, never printed, and created with mode 0600 where the file system has POSIX modes (Windows shows 644). Then it builds the Shell, Operations and Management's UI from the frontend checkout, and starts everything: `demo up` builds the images of the three services, the BFF and Keycloak, and returns when every container is healthy. Last, `demo_install` runs `deploy/keycloak/install.sh`, which sets the service accounts' secrets in Keycloak (M1-4): until then the services' configuration sync fails with `TOKEN_UNAVAILABLE`. It prints the one-time passwords of `hookferry-admin` and `operator` once, to that terminal.

```bash
demo_refusals() {
  local problems
  problems=$(
    [ -z "${DOCKER_HOST:-}" ] || echo "DOCKER_HOST is set: unset it and use a context for this machine's daemon"
    docker context inspect --format '{{.Endpoints.docker.Host}}' "$DEMO_CONTEXT" 2>/dev/null |
      grep -Eq '^(unix|npipe)://' || echo "the Docker context $DEMO_CONTEXT is not this machine's daemon"
    [ "$(git -C ../HookFerry-Frontend rev-parse HEAD 2>/dev/null)" = "$(cat deploy/verify/frontend-revision)" ] &&
      [ -z "$(git -C ../HookFerry-Frontend status --porcelain --untracked-files=no)" ] ||
      echo "../HookFerry-Frontend is not at the revision in deploy/verify/frontend-revision, without changes"
    [ ! -e "$DEMO_ENV" ] || echo "$DEMO_ENV exists"
    for filter in "name=$DEMO_PROJECT" "label=com.docker.compose.project=$DEMO_PROJECT"; do
      for kind in container volume network; do
        all=; [ "$kind" = container ] && all=-a
        found=$(demo_docker "$kind" ls -q $all --filter "$filter") || echo "docker $kind ls failed"
        [ -z "$found" ] || echo "a $kind matches $filter"
      done
    done
    found=$(demo_docker image ls -q --filter "reference=hookferry-*:$DEMO_TAG") || echo "docker image ls failed"
    [ -z "$found" ] || echo "an image is tagged $DEMO_TAG"
    found=$(python deploy/verify/verify_stack.py preflight --port-base "$DEMO_PORT" --edge-subnet "$DEMO_NET.0/28" 2>&1) ||
      printf 'preflight refused (exit %s):\n%s\n' "$?" "$(printf '%s\n' "$found" | grep -vE '^(PASS|SKIP|==)')"
  )
  [ -z "$problems" ] && return 0
  printf 'refused, nothing was created:\n%s\n' "$problems"
  return 1
}

demo_create() {
  (
    set -C; umask 077    # noclobber: refuse to overwrite; 0600
    {
      while IFS= read -r line; do
        case "$line" in
          [A-Z]*=) printf '%s%s\n' "$line" "$(openssl rand -hex 32)" ;;
          *)       printf '%s\n' "$line" ;;
        esac
      done < deploy/.env.example
      printf '%s\n' "HOOKFERRY_DASHBOARD_PORT=$DEMO_PORT" "HOOKFERRY_WEBHOOK_PORT=$((DEMO_PORT + 1))" \
        "HOOKFERRY_POSTGRES_PORT=$((DEMO_PORT + 2))" "HOOKFERRY_RABBITMQ_PORT=$((DEMO_PORT + 3))" \
        "HOOKFERRY_RABBITMQ_UI_PORT=$((DEMO_PORT + 4))" "HOOKFERRY_TEST_DESTINATION_PORT=$((DEMO_PORT + 5))" \
        "HOOKFERRY_KEYCLOAK_ADMIN_PORT=$((DEMO_PORT + 6))" "HOOKFERRY_REDIS_PORT=$((DEMO_PORT + 7))" \
        "HOOKFERRY_EDGE_SUBNET=$DEMO_NET.0/28" "HOOKFERRY_EDGE_IP_RANGE=$DEMO_NET.8/29" \
        "HOOKFERRY_EDGE_ADDRESS=$DEMO_NET.2"
      for app in $DEMO_APPS; do
        printf 'HOOKFERRY_%s_IMAGE=hookferry-%s:%s\n' "$(echo "$app" | tr a-z- A-Z_)" "$app" "$DEMO_TAG"
      done
    } > "$DEMO_ENV"
  ) || return 1
  for app in shell operations management-ui; do   # management-ui is built from apps/management (M1-5)
    demo_docker build --tag "hookferry-$app:$DEMO_TAG" --file "../HookFerry-Frontend/apps/${app%-ui}/Dockerfile" \
      ../HookFerry-Frontend || return 1
  done
  demo up -d --wait && demo_install
}

demo_refusals && demo_create
```

Ports and the subnet are checked, not reserved: start one demonstration at a time on the same ones. A refused check leaves nothing to clean up. If `demo_create` stops after writing the env file, section 9 removes what it created.

## 4. The 15 steps by hand

Two more functions, in the same Git Bash session:
- `send` posts one webhook through the edge with the correlation ID it is given, and prints the answer and its status code. As in the README, the token goes from the env file to curl on standard input, in a curl config line, never into an argument or a variable.
- `q` runs one query as the superuser inside the demo's PostgreSQL container, which needs no password.

```bash
send() {
  sed -n "s#^HOOKFERRY_DEV_SEED_TOKEN=\(.*\)#url = \"http://127.0.0.1:$((DEMO_PORT + 1))/hooks/\1\"#p" "$DEMO_ENV" |
    curl -s -K - -w '\n%{http_code}\n' -H 'Content-Type: application/json' -H "X-Correlation-ID: $1" \
      --data-binary "{\"demo\":\"$1\"}"
}
q() { demo exec -T postgres psql -X -U postgres -d "$1" -tAc "$2"; }
```

Then the steps, each followed by its own identifiers:

```bash
# 1, 2. PostgreSQL, RabbitMQ and the three services (and the BFF, since M1-1) are healthy; ports are published on
# 127.0.0.1 only
demo ps --format '{{.Service}}\t{{.Status}}\t{{.Ports}}'

# 3. Management seeded one ACTIVE GENERIC endpoint
q hookferry_management "select id, status, source_type, config_version from endpoint"
# 4. Ingestion and Delivery copied it: the same ID, ACTIVE, the same config_version
q hookferry_ingestion "select endpoint_id, status, config_version from endpoint_replica"
q hookferry_delivery "select endpoint_id, status, config_version from endpoint_replica"

# 5, 7. One webhook through the edge: 200 and a JSON event ID
send demo-0001
event=<the eventId>

# 6, 8. The event and its outbox record, committed before the 200; the relay published it (DISPATCHED)
q hookferry_ingestion "select e.event_id, e.correlation_id, o.message_id, o.status from intake_event e
  join outbox_message o using (event_id) where e.event_id = '$event'"
message=<the message_id>

# 9. Delivery stored the event and recorded its Broker Message ID once
q hookferry_delivery "select message_id, event_id from processed_message where message_id = '$message'"
# 10, 12. One INITIAL run, SUCCEEDED after one attempt with status 200
q hookferry_delivery "select kind, status, attempt_count from delivery_run where event_id = '$event'"
q hookferry_delivery "select a.attempt_number, a.outcome, a.status_code from delivery_attempt a
  join delivery_run r using (run_id) where r.event_id = '$event'"
# 11. The test destination received it, the event ID in a header
curl -s "http://127.0.0.1:$((DEMO_PORT + 5))/__admin/requests" | grep -o '"X-HookFerry-Event-Id" *: *"[^"]*"'
# 13. The query API, through the dashboard listener and the BFF: the event, its run, its attempt and its correlation ID
curl -s "http://127.0.0.1:$DEMO_PORT/api/delivery/events/$event"
```

**14, 15.** Open `http://127.0.0.1:32300/operations` (the port is `DEMO_PORT`) in a browser:
- Operations loads inside the Shell, and the list shows the event: Succeeded, 1 attempt, last response 200.
- Its detail shows the correlation ID `demo-0001`, the body's SHA-256 and the run: `INITIAL`, Succeeded, attempt 1, HTTP 200.

**Recorded on 4 Dec 2026** (section 7), trimmed:

```text
$ q hookferry_management "…"          edc2df1c-cc35-4cef-a36d-48edc088de06|ACTIVE|GENERIC|1
$ q hookferry_ingestion "…replica"     edc2df1c-cc35-4cef-a36d-48edc088de06|ACTIVE|1
$ q hookferry_delivery "…replica"      edc2df1c-cc35-4cef-a36d-48edc088de06|ACTIVE|1
$ send demo-0001                       {"eventId":"f3910122-4b76-446f-b9f4-7a71ffde1e45"}
                                       200
$ q hookferry_ingestion "…outbox"      f3910122-…|demo-0001|a42b885f-f22b-4122-966b-df5fa7a7e9c9|DISPATCHED
$ q hookferry_delivery "…processed"    a42b885f-…|f3910122-…
$ q hookferry_delivery "…run"          INITIAL|SUCCEEDED|1
$ q hookferry_delivery "…attempt"      1|SUCCEEDED|200
$ curl …/__admin/requests              "X-HookFerry-Event-Id" : "f3910122-4b76-446f-b9f4-7a71ffde1e45"
$ curl …/api/delivery/events/$event    {"eventId":"f3910122-…","correlationId":"demo-0001", …,
                                        "runs":[{"kind":"INITIAL","status":"SUCCEEDED","attemptCount":1,
                                        "attempts":[{"outcome":"SUCCEEDED","statusCode":200, …}]}]}
```

The stored headers hold no token: it travels only in the request path.

## 5. Follow one correlation ID

The webhook in section 4 carries `X-Correlation-ID: demo-0001`. Every part logs it in a field of its JSON lines: `correlation_id` in the edge's access log, `correlationId` in the services' logs. Ingestion stores it with the event, and Delivery's API returns it.

```bash
demo logs --no-log-prefix edge | grep '"correlation_id":"demo-0001"'
demo logs --no-log-prefix ingestion-service delivery-service | grep '"correlationId":"demo-0001"' |
  grep -o '"message":"[^"]*"'
```

Recorded on 4 Dec 2026:

```text
{"time":"…","listener":"8081","method":"POST","route":"webhook","status":200,…,"correlation_id":"demo-0001"}
"message":"Webhook accepted"                ← Ingestion, the request
"message":"Outbox record dispatched"        ← Ingestion, the relay
"message":"Event stored"                    ← Delivery, the consumer
"message":"Webhook delivered"               ← Delivery, the dispatcher
```

Ingestion also logs its first RabbitMQ connection under the same ID: the relay opened it to publish this event. The edge's line holds only a route label, never the path with the token. The test destination never receives the ID: Delivery does not forward `X-Correlation-ID`.

Since M1-1, a request to the query API through the dashboard is logged under its own correlation ID by the edge (route `api`) and the BFF (`Relayed to Delivery`, with the route's name, status and outcome). Delivery logs no line for a query it answers. Not recorded by hand; the automated run checks it (T2).

## 6. Outages by hand

Each case sends one more webhook with the `send` function from section 4 and follows it by event ID. The automated `outages` phase runs the same cases (D1 to D7) and checks every observation below. It also recreates Delivery at another address (D8, M1-1), a case with no step by hand.

**When a service is down, the edge answers** `502 upstream-unavailable`. In the first seconds after a container stops, it can also answer `504 upstream-timeout`. The edge looks each service up again every 5 s; until then it may still try the old address and give up after its 2 s connect timeout. Either way, nothing reached the service, so nothing was stored.

**RabbitMQ down, then Ingestion killed (D1, D2).** This proves durable acceptance across a crash: the event is accepted but not yet published when Ingestion dies.

```bash
demo stop rabbitmq
send demo-0002                                   # 200 {"eventId":"…"}: Ingestion accepts without the broker
event=<the eventId>
q hookferry_ingestion "select message_id, status from outbox_message where event_id = '$event'"   # PENDING
demo kill -s SIGKILL ingestion-service
send demo-0003                                   # 502 (or 504) Problem Details from the edge; nothing stored
q hookferry_ingestion "select message_id, status from outbox_message where event_id = '$event'"   # same row, PENDING
# Plain docker start: 'demo start' would start RabbitMQ too, as a dependency of Ingestion
demo_docker start "$DEMO_PROJECT-ingestion-service-1"
demo ps -a ingestion-service rabbitmq            # Ingestion healthy (about 10 s), RabbitMQ still exited
q hookferry_ingestion "select message_id, status from outbox_message where event_id = '$event'"   # still PENDING
demo start rabbitmq                              # within seconds: the same message_id, DISPATCHED, then delivered
```

**Delivery down (D3 to D5).** The message waits in the durable queue, even across the broker's recreation.

```bash
demo stop delivery-service
send demo-0004                                   # 200; its outbox row becomes DISPATCHED
demo exec rabbitmq rabbitmqctl list_queues -p hookferry name messages   # delivery.events 1
curl -s -o /dev/null -w '%{http_code}\n' "http://127.0.0.1:$DEMO_PORT/api/delivery/events"   # 502 from the BFF; the Shell loads
demo up -d --no-deps --force-recreate --wait rabbitmq                   # a new broker container, same volume
demo exec rabbitmq rabbitmqctl list_queues -p hookferry name messages   # delivery.events 1: the message is kept
demo start delivery-service                      # consumed, delivered, the queue back to 0
```

**Management down (D6).** Ingestion and Delivery work from their own copies of the configuration.

```bash
demo stop management-service
send demo-0005                                   # 200, then delivered as usual
demo start management-service
```

**At least once (D7).** Every accepted event reaches the destination at least once, and every run ends `SUCCEEDED`. An event received twice would be counted and reported, not refused: HookFerry never claims exactly-once delivery.

## 7. Results

Recorded on 4 Dec 2026, on Windows 11 with Docker Desktop (Engine 28.3.0, Compose 2.38.1) and Python 3.14.0. The checkouts were fresh clones: HookFerry-Backend at `ec515b5` (S14's last code change) and HookFerry-Frontend at `7fa2b83`, the pinned revision.

**Automated (section 2), two complete runs:**

| Run | Checks | Passed | Failed | Skipped | Manual | Time |
| --- | --- | --- | --- | --- | --- | --- |
| `20261204t125917-713311` | 182 | 177 | 0 | 3 | 2 | 366 s |
| `20261204t130532-545ab2` | 182 | 177 | 0 | 3 | 2 | 352 s |

- **Skipped:** the two POSIX file-mode checks (X1, I1) and the host-route check (P3), none of which Windows can run.
- **Manual:** the browser rendering of steps 14 and 15, checked by hand below.
- **D1:** while Ingestion was down, the edge answered `504 upstream-timeout` in both runs (section 6 explains why). Nothing was stored.
- **D7:** no event was received more than once.
- **O1:** every container, volume, network and image the runs did not create was unchanged. A separate snapshot of the machine's Docker resources, taken before the first run and after the second, was identical too.

**M1-3 (5 Dec 2026, same machine, uncommitted M1-3 working tree on `feature/m1-3-bff-login`):** run `20261205t170144-da15b1`, 277 checks: 272 passed, 0 failed, 3 skipped (the same three), 2 manual. The new checks A8 and L1 to L9 all passed: the dashboard user signed in through Keycloak's real form and chose a new password, the session survived a restart of the BFF, the 20 s idle and 60 s absolute timeouts ended sessions on time, and with Redis stopped the API answered 503 while a webhook was accepted and delivered.

**M1-3 frontend (6 Dec 2026, same machine, HookFerry-Frontend at the pinned `6bc6fc9`):** run `20261206t032528-6770b7`, 280 checks: 275 passed, 0 failed, 3 skipped (the same three), 2 manual. L10 passed: `/login` is the Shell's page, and the Shell's scripts sign in and out through the BFF with the CSRF header. In the built-in browser, against a disposable stack with this frontend: the sign-in through Keycloak's form, with its password change, returned to `/operations` with the events; scripts saw only the `XSRF-TOKEN` cookie and nothing in `localStorage` or `sessionStorage`; sign-out showed "You signed out", and the next sign-in asked for the password again.

**M1-4 frontend (14 Dec 2026, same machine, HookFerry-Frontend at the pinned `7fb878c`):** run `20261214t131555-8c5d4e`, 314 checks: 308 passed, 1 failed, 3 skipped (the same three), 2 manual. The failure was R8 for Operations: the check read only the chunks the remote entry names, not the App chunk they import. With the check fixed, run `20261214t133759-5cf8ca` (`--phases auth`): 101 checks, 99 passed, 0 failed, 2 skipped; both R8 checks passed. What the code does after a session change, a 401 or a 403 is covered by HookFerry-Frontend's Vitest tests (ADR 0003), not checked in a browser here.

**M1-7 (16 Dec 2026, same machine, HookFerry-Frontend at the pinned `8c66ca0`):** run `20261216t100400-365528`, phases `infra` and `privacy`: 97 checks, 94 passed, 0 failed, 3 skipped (the platform's usual three). V2: the reveal answered the six masked markers, and 403 without the CSRF token and for the user without the role; V5 read about 0.6–0.7 MB of static files per image; V6 reported the webhook's markers, the ingest tokens and the destination's marker in the dumps, and no infrastructure secret; X2 found no marker outside the test destination's log. An earlier run with `management` and `persistence` too (`20261216t095204-56c83d`, 136 checks, 1 failed) failed V7 only: it read the event before Delivery had stored it, and now waits for it.

**M1-6 (16 Dec 2026, same machine):** run `20261216t030708-625b67`, phases `infra`, `ssrf` and `persistence`: 99 checks, 96 passed, 0 failed, 3 skipped (the platform's usual three). S3: the seed's endpoint ended `BLOCKED` `DESTINATION_BLOCKED` with nothing at the test destination; S4: `host.docker.internal` on Docker Desktop ended `CONNECTION_ERROR` `CONNECT_FAILED`. The Linux run of `extra_hosts` is CI's stack job.

**M1-5 pin bump (15 Dec 2026, same machine, HookFerry-Frontend at the pinned `970cc25`):** run `20261215t135042-40055e`, all seven phases: 346 checks, 341 passed, 0 failed, 3 skipped (the same three), 2 manual. Group M measured: a new token accepted after 1.0 s (M2); after a rotation the new token after 0.2 s and the old one refused at once (M3); with the notifications unrouted, the change applied by reconciliation after 16.5 s, and 0.5 s once bound again (M6); after Management's database was recreated, an endpoint it no longer has refused after 41.1 s (M8). Earlier runs of that day found two problems, both fixed in the same pull request: Management refused the test destination in the development file, which allowed it only to Delivery; and M8 failed once because a replica could tombstone the seed endpoint while Management served its internal API before its seed ran, then ignore the endpoint at version 1 (ADR 0011: a tombstone of a replaced replica now has `config_version` 0). The Management screens in a browser are not checked here: HookFerry-Frontend's Vitest tests cover them (its ADR 0004).

**By hand (sections 3 to 6), on a third fresh project:**
- `demo up -d --wait` returned in 50 s, with the images' build cache warm.
- Steps 1 to 13 and the correlation trace showed what sections 4 and 5 record.
- **Steps 14 and 15**, in the Claude desktop app's built-in browser (Chromium-based): the Operations list showed the event Succeeded with response 200, and its detail showed the run and attempt. The console had no message, so no Content Security Policy violation.
- **Outages:**
  - RabbitMQ down: the webhook was accepted with a `PENDING` record.
  - Ingestion killed with SIGKILL: the edge answered 502 the first time and 504 the second, nothing was stored, and the record kept its message ID.
  - After Ingestion restarted, the record stayed `PENDING` until RabbitMQ was back. About 5 s later the same message ID was `DISPATCHED`, then processed once and `SUCCEEDED`.
  - Delivery down: the message waited in `delivery.events` (1 message), survived the broker's recreation, and was delivered once Delivery returned; the queue went back to 0. The dashboard API answered 502 while the Shell answered 200.
  - Management down: the webhook was accepted and delivered.
  - All five accepted events ended `SUCCEEDED`, and the destination received each once.
- **A correction from this run:** `demo start ingestion-service` also started RabbitMQ, a dependency, so section 6 now uses `docker start` for that step. The automated check always used `docker start`.
- Section 9's cleanup left nothing behind: the snapshot comparison was again identical.
- This run used an earlier section 3, with the fixed project name `hookferry-demo`, fixed image tags and env file, and no checks before creating. Sections 3, 4, 6 and 9 now use one name per demonstration, and were run again as below.

**The runbook's names and refusals, run again on 4 Dec 2026** in a fresh clone of this branch, from the document's own bash blocks:
- **Refusals:** `demo_refusals` passed with nothing in the way, and refused each of these, with `demo_create` never reached:
  - an existing env file;
  - a volume named with the project;
  - a network carrying the project's Compose label;
  - an image tagged `demo-<ID>`;
  - `DOCKER_HOST` set;
  - a context that does not exist;
  - a port of the range in use;
  - a Docker network on the subnet;
  - a changed frontend checkout.
- **Inherited variables:** the shell exported `HOOKFERRY_WEBHOOK_PORT`, `HOOKFERRY_EDGE_SUBNET`, `HOOKFERRY_SHELL_IMAGE`, `POSTGRES_PASSWORD`, `COMPOSE_PROJECT_NAME=hookferry`, `COMPOSE_PROFILES` and `COMPOSE_FILE`. None reached Compose. The edge published the env file's ports 32300 and 32301, its network had the env file's subnet, the Shell ran its `demo-<ID>` image, and every container was healthy in project `hookferry-demo-<ID>`.
- Section 4's webhook was `DISPATCHED`, then `SUCCEEDED` after one attempt.
- Section 6's first case: with RabbitMQ stopped and Ingestion killed, `demo_docker start` brought Ingestion back alone, and RabbitMQ stayed exited. The record stayed `PENDING` until RabbitMQ started, then became `DISPATCHED` and `SUCCEEDED`.
- Section 9 left no container, volume, network, image tag or env file of the demonstration. A snapshot of every container, volume, network and image on the machine (6, 81, 5 and 34) was identical before and after.

**M1-1, recorded on 5 Dec 2026** on the same machine (Engine 28.3.0, Python 3.14.0), with HookFerry-Backend at `e011ea7` and HookFerry-Frontend at `7fa2b83`:
- **Automated, one complete run without `--keep`** (`20261205t003643-8f3905`, about 7 min): 211 checks, 206 passed, 0 failed, 3 skipped and 2 manual, as above. Cleanup removed everything of the run (O2), and every container, volume, network and image it did not create was unchanged (O1).
- **E7 over TCP:** from the BFF's container, Delivery's address on the default network answered `HTTP/1.1 200`; from the edge's and the Shell's, `nc` got no connection and exited 1 after its 3 s timeout.
- **D8:** Delivery was recreated at another address while the BFF kept running; one placeholder took the old address. Every answer before the BFF's first 200 was its own 504, and its container, start time and restart count were unchanged. An earlier run of the edge and outages phases alone (`20261205t002736-a03c4b`, the same code before it was committed: 126 checks, 124 passed, 0 failed) gave the first figures:
  - `20261205t002736-a03c4b`: Delivery answered at its new address 16.1 s after the recreation began, and the BFF relayed again 9.5 s later, 25.6 s after the recreation began, after seven 504s.
  - `20261205t003643-8f3905`: 12.1 s, then 12.8 s later, 24.9 s after the recreation began, after eight 504s.
  - Both fit the JDK's default cache of a lookup, 30 s from the BFF's last lookup before Delivery stopped; the runs do not measure that bound itself.
- **Sections 3 and 9, in fresh clones,** from the document's own bash blocks, with a `hookferry-bff:local` present (a second tag of the pinned Nginx image, made for the check). Before `ab57bce` the env file named no BFF image, so Compose's default `hookferry-bff:local` applied. Now every container ran its `demo-<ID>` image, the BFF's included, and the dashboard API answered 200 through the demonstration's edge. `hookferry-bff:local` kept its image ID. Section 9 removed exactly the six `demo-<ID>` tags, and a snapshot of every image, container, volume and network was identical before and after.

**Linux:** the `stack` job runs the same script on GitHub's ubuntu-24.04 runner, from the S14 pull request on. Its first result is that pull request's job log.

## 8. Limitations

- **Linux** evidence comes only from GitHub's ubuntu-24.04 x86_64 runner, whose Docker version the job prints. Docker Desktop refuses its CLI inside its own WSL distribution, and installing another distribution is a system-wide change, so Linux was not run locally.
- **Windows** (Docker Desktop on WSL 2):
  - Host and VPN routes are not checked for collisions, only Docker networks (P3).
  - The file-mode checks are skipped: the env file's 0600 (X1) and the init script's executable bit in the checkout (I1). The Git index's `100755` is still checked.
  - The stored source address is what the edge saw: on Docker Desktop, an address of its own network rather than the client's.
- **Not run:** macOS and arm64 (TD-7). The base images are multi-platform; HookFerry's own images are built for the host's architecture only.
- **Browser rendering** (steps 14 and 15) is checked by hand, on Windows only. CI checks the files and the API answers the dashboard is built from, not what a browser shows.
- **Kept as S13 evidence, not repeated here:** load, memory under load, shutdown timing, the 60 s upstream timeout and replacing one app ([ADR 0005](adr/0005-containers-and-the-nginx-edge.md)).
- **Cross-repository drift:** a HookFerry-Frontend change that breaks the stack is noticed only when `deploy/verify/frontend-revision` moves.
- **Delivery is at least once.** The outage checks count events received more than once instead of failing on them; none has been seen in the recorded runs.

## 9. Clean up

Everything here is named with the demonstration's ID; nothing else is touched. From a new shell, set `DEMO_ID` and run section 3's second block first.

```bash
demo down -v --remove-orphans      # project hookferry-demo-<ID> only: its containers, networks and volumes
for app in $DEMO_APPS; do
  demo_docker image rm "hookferry-$app:$DEMO_TAG"    # only this tag; an image another tag still names stays
done
rm -f "$DEMO_ENV"
for kind in "container ls -a" "volume ls" "network ls"; do
  demo_docker $kind -q --filter "name=$DEMO_PROJECT"    # prints nothing: nothing of the demonstration is left
done
```
