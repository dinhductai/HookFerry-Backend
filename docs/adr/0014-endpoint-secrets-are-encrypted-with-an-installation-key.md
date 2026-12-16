# 0014. Endpoint secrets are encrypted with an installation key

- **Status:** Proposed
- **Date:** 2026-12-16
- **Deciders:** project owner
- **Related:** M1-8 (proposal G1–G7, Q1–Q6 approved 2026-12-16), PRD NFR-12 and AC-17, architecture security row, HookFerry-Backend #40, ADR 0012, ADR 0013, TD-73

## Context

NFR-12 asks for destination credentials, and later GitHub secrets, to be encrypted at rest with an installation key. Before M1-8, M1-7's stack check (V6) found them in plain text:

- in Management, the ingest token (unique, looked up by value) and the destination URL;
- in Delivery, the destination, in the endpoint replica and in each run's snapshot.

SQL compares the snapshot with `<>` to cancel queued runs when a destination changes (M1-5). Ingestion already stores only the token's SHA-256. Nothing else holds these values:

- Management's outbox and the RabbitMQ messages carry no setting;
- Delivery's query API never reads the destination.

The services share no code (ADR 0012 copied its address table for the same reason). Every service image runs read-only as a non-root user.

## Decision

Management and Delivery encrypt every ingest token and destination they store with one installation key.

**The key:**

- `HOOKFERRY_INSTALLATION_KEY` is 32 random bytes as 64 hexadecimal characters, the format of every generated secret in `deploy/.env`.
- It is required at start. No message quotes it.
- Ingestion never receives it.

**The encryption, with the JDK only:**

- **Cipher:** AES-256-GCM, with a random 96-bit nonce for every write.
- **Additional data:** the value's table, column and row ID, so a value copied to another row or column does not decrypt.
- **Stored form:** `hfenc1:<keyId>:<base64url(nonce‖ciphertext‖tag)>`, in text columns.
- **Derived keys:** the encryption key, a digest key and a key ID come from the installation key through HKDF-Expand with HMAC-SHA256 and fixed labels. A value written with another key is reported with both key IDs.
- **Comparisons:** where SQL must compare a value, a keyed digest (HMAC-SHA256) is stored beside it:
  - Management's `destination_digest`;
  - Delivery's `destination_digest` on the replica and on each run.

  Management's unique token lookup uses `ingest_token_sha256`: the token holds 256 random bits, so a plain SHA-256 is enough.
- **Where:** the repositories encrypt on write and decrypt on read; the rest of each service sees plain values.
- **Shared code:** each service holds a copy of `SecretBox`, with the same test vectors, computed apart from the code.

**Existing rows:**

- A Flyway Java migration per service (Management V5, Delivery V7), a Spring bean that receives the key, encrypts them in the transaction that changes the schema.
- Check constraints then refuse any value without `hfenc1:`.
- The migration is one-way: rolling back means restoring the backup taken before the upgrade.

**What stays plain:** webhook header values, query strings and bodies, which are forwarded unchanged (TD-73).

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| A Compose secret from `.env` (`secrets: environment:`), as the card says | The key is not in the container's environment or `docker inspect` | Compose refuses it for read-only services: "`file` is the sole supported option" | Not possible with read-only containers (Q1 fallback) |
| A secret file, `deploy/secrets/installation-key` | Matches the architecture's "Compose secret files" | A bind mount keeps the host's owner and mode: a `600` file is unreadable by the non-root user on Linux | Readability needs per-host permissions |
| PostgreSQL `pgcrypto` | Encryption in SQL | The key travels in every statement, and can reach PostgreSQL's logs | The key would leave the services |
| A library (Tink, Bouncy Castle) | Key rotation and formats built in | A new dependency for a few dozen lines of JDK code | Not proportionate (no new dependency without need) |
| Show the ingest token once and store only its hash | Nothing reversible stored | Losing the URL means rotating it; UI and API change | Q2: keep showing it, encrypted |
| Deterministic encryption (no digest column) | SQL compares the ciphertext | Equal values are visible as equal; nonce reuse risks with GCM | A random nonce and a separate digest |

## Consequences

- **Positive:**
  - A database dump or backup no longer exposes ingest tokens or destination credentials. The stack check's V6 fails if one does.
  - The format names its key, so a wrong key is reported as such and not as damaged data.
  - GitHub secrets (M2) can use the same format, binding and key.
- **Trade-offs accepted:**
  - **The key reaches the services as an environment variable,** like the database passwords: anyone who can inspect the containers can read it, and so can read the database anyway.
  - **Two copies of the crypto code.**
  - **The key cannot change:** there is no re-encryption yet (TD-76).
  - **A lost key cannot be recovered:** every ingest token must then be rotated and every destination entered again.
  - **The upgrade cannot be undone without a backup.**
  - **Delivery decrypts a run's snapshot on every claim,** a few microseconds per attempt.
- **Risks and follow-ups:**
  - Key rotation (TD-76).
  - The key travels with `deploy/.env`: the README says to back it up with the databases and never to change it.

## Verification

- **`SecretBox` unit tests, the same in both services:**
  - the derived values against independently computed vectors;
  - a value sealed by the raw JDK cipher read back;
  - fresh nonces;
  - moved, changed, malformed and plain values, and another key's values, refused without quoting them.
- **Repository integration tests:** stored rows hold no plain token or destination; the "unchanged" upsert still compares; the schema refuses plain values.
- **Migration tests:** V5 and V7 against rows stored in plain text by the earlier versions.
- **The stack check:**
  - V6: every dump of HookFerry's databases holds no infrastructure secret, ingest token or destination marker;
  - every endpoint, replica and run row is encrypted;
  - the generated installation key is in no log, file or dump.
