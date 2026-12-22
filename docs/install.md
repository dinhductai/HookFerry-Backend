# Install HookFerry

HookFerry runs on one machine with Docker Compose. Nothing is reachable from other machines: every port listens on `127.0.0.1` only. A provider on the internet reaches the webhook port only through a tunnel or a TLS proxy that you add in front of it.

Run every command in Bash (Git Bash on Windows), from the root of this repository.

## 1. Before you start

- Docker Engine 25 or later (28 or later on Linux) and Docker Compose 2.23.1 or later.
- Memory: HookFerry used 1.7 GiB, and 2.2 to 2.4 GiB with an optional profile, on a Docker with 7.7 GiB ([measurements](release/m1-release-check.md#memory-per-profile)). Building the images needs more for a while.
- Git, OpenSSL and Python 3.10 or later.
- HookFerry-Frontend checked out beside this repository.

**Check the ports and the network first.** HookFerry needs ports 8080, 8081 and 8180, and the subnet `172.31.250.0/28` for its edge network. If a network or VPN already uses that subnet, Compose cannot start, or that network stops working (TD-49):

```bash
python deploy/verify/verify_stack.py preflight --edge-subnet 172.31.250.0/28
```

- It creates nothing. A `P3` failure means the subnet overlaps a Docker network or, on Linux, a route of this machine. A failure about ports concerns the script's own ports, 32100 and up, not HookFerry's.
- On Windows and macOS it cannot see the machine's routes. Compare with `route print -4` or `netstat -rn`, with your VPN connected.
- To use another subnet, set all three lines in `deploy/.env` after step 2. The address must be in the subnet and outside the range:

  ```text
  HOOKFERRY_EDGE_SUBNET=172.31.240.0/28
  HOOKFERRY_EDGE_IP_RANGE=172.31.240.8/29
  HOOKFERRY_EDGE_ADDRESS=172.31.240.2
  ```

## 2. Create the secrets

```bash
[ -e deploy/.env ] || while IFS= read -r line; do
  case "$line" in
    [A-Z]*=) printf '%s%s\n' "$line" "$(openssl rand -hex 32)" ;;
    *)       printf '%s\n' "$line" ;;
  esac
done < deploy/.env.example > deploy/.env
```

It fills every empty value with a random secret and never overwrites an existing file. **Keep a copy of `deploy/.env` somewhere safe.** Without its `HOOKFERRY_INSTALLATION_KEY`, the stored webhook tokens and destinations cannot be read again.

## 3. Build and start

```bash
(cd ../HookFerry-Frontend && git fetch && git checkout "$(cat ../HookFerry-Backend/deploy/verify/frontend-revision)" &&
  docker build --tag hookferry-shell:local --file apps/shell/Dockerfile . &&
  docker build --tag hookferry-operations:local --file apps/operations/Dockerfile . &&
  docker build --tag hookferry-management-ui:local --file apps/management/Dockerfile .)

docker compose -f deploy/docker-compose.yml --profile app up -d --wait
deploy/keycloak/install.sh docker compose -f deploy/docker-compose.yml --profile app
```

The first build takes several minutes. `install.sh` prints two one-time passwords, **once**: write them down until you have signed in.

| Account | Signs in at | For |
| --- | --- | --- |
| `operator` | <http://hookferry.localhost:8080> | The dashboard |
| `hookferry-admin` | <http://127.0.0.1:8180/auth/admin/> | Keycloak: accounts and passwords |

Sign in to both now. Keycloak asks each for a new password of at least 12 characters.

## 4. Receive the first webhook

1. In the dashboard, open **Management**, create a project, then an endpoint with the URL that should receive the webhooks.
2. Copy the webhook URL it shows and send something to it:

   ```bash
   curl -H 'Content-Type: application/json' --data '{"hello":"HookFerry"}' '<webhook URL>'
   ```

   The answer is `{"eventId":"…"}`: the webhook is stored, and will be delivered even if a service stops now.
3. Open **Operations**: the event is at the top, with its status, attempts and latency.

A destination on this machine or a private network is refused by default. If you need one, set `HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS=true` in `deploy/.env` and run the `up` command again. That lets webhooks reach your private network, so leave it off otherwise. From a container, this machine is not `localhost`.

Delivery is at least once: after a crash, a destination can receive an event again. It can recognise the repeat by the header `X-HookFerry-Event-Id`.

## 5. Optional profiles

```bash
# Logs and metrics in Grafana, http://127.0.0.1:3000
docker compose -f deploy/docker-compose.yml --profile app --profile observability up -d --wait

# Service discovery with Eureka: first set HOOKFERRY_DISCOVERY_ENABLED=true in deploy/.env
docker compose -f deploy/docker-compose.yml --profile app --profile discovery up -d --wait
```

HookFerry works the same without them. The [README](../README.md#logs-and-metrics-observability-profile) describes both.

## 6. Stop, back up, upgrade

**Stop:** `docker compose -f deploy/docker-compose.yml --profile app down` keeps all data in Docker volumes. **Adding `-v` deletes every webhook and account.**

**Back up** with the stack stopped, both volumes together: a webhook on its way to delivery may be in RabbitMQ only.

```bash
export MSYS_NO_PATHCONV=1   # Git Bash on Windows would rewrite /data
docker compose -f deploy/docker-compose.yml --profile app down
mkdir -p backup
image=$(grep -m1 -Eo 'postgres:[^[:space:]]+@sha256:[0-9a-f]{64}' deploy/docker-compose.yml)
for volume in postgres-data rabbitmq-data; do
  docker run --rm --entrypoint tar -v "hookferry_$volume:/data:ro" "$image" -C /data -cz . > "backup/$volume.tgz"
done
docker compose -f deploy/docker-compose.yml --profile app up -d --wait
```

Store the two files with the copy of `deploy/.env`. They hold the webhooks' bodies and headers, so protect them like the secrets.

**Restore** on a machine without HookFerry data, with the same revision and the same `deploy/.env`, before the first start:

```bash
export MSYS_NO_PATHCONV=1
image=$(grep -m1 -Eo 'postgres:[^[:space:]]+@sha256:[0-9a-f]{64}' deploy/docker-compose.yml)
docker compose -f deploy/docker-compose.yml --profile app create
for volume in postgres-data rabbitmq-data; do
  docker run --rm -i --entrypoint tar -v "hookferry_$volume:/data" "$image" -C /data -xz < "backup/$volume.tgz"
done
docker compose -f deploy/docker-compose.yml --profile app up -d --wait
```

**Upgrade:** back up, `git pull`, add the keys `.env.example` gained ([README](../README.md#1-create-deployenv-once)), then repeat step 3. `install.sh` changes no existing account. Going back to an older version means restoring the backup: the databases only migrate forward.

## 7. Lost passwords

**The dashboard's:** sign in to Keycloak as `hookferry-admin`, choose the realm **hookferry**, then **Users**, `operator`, **Credentials**, **Reset password**.

**`hookferry-admin`'s:** create a temporary administrator while Keycloak is stopped. Choose a password for it when asked:

```bash
read -rsp 'Temporary password: ' RECOVERY_PASSWORD && export RECOVERY_PASSWORD
docker compose -f deploy/docker-compose.yml --profile app stop keycloak
docker compose -f deploy/docker-compose.yml --profile app run --rm --no-deps -e RECOVERY_PASSWORD keycloak \
  bootstrap-admin user --username recovery --password:env RECOVERY_PASSWORD --no-prompt --optimized
docker compose -f deploy/docker-compose.yml --profile app up -d --wait keycloak
unset RECOVERY_PASSWORD
```

Sign in as `recovery` at <http://127.0.0.1:8180/auth/admin/>, reset `hookferry-admin`'s password in the realm **master** the same way, sign in as `hookferry-admin`, and delete `recovery`. Webhooks are still accepted and delivered while Keycloak is down.
