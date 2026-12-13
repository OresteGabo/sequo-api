# Production Deployment

For the isolated staging release and outstanding launch gates, use `docs/TASK28_RELEASE_RUNBOOK.md`. Do not use the production project or database as a staging target. Production auto-deployment requires both `AUTO_DEPLOY_ENABLED=true` and `PAID_LAUNCH_APPROVED=true`; keep paid launch disabled while provider and operational gates are missing.

This project can run on a single Linux VPS with Docker Compose. The default Compose setup is sized for a small 4GB RAM server and runs the Spring Boot API with PostgreSQL.

## VPS Prerequisites

Install Docker Engine and the Compose plugin on the VPS, then make sure your user can run Docker:

```bash
docker --version
docker compose version
```

Recommended VPS baseline:

| Resource | Recommendation |
| --- | --- |
| RAM | 4GB minimum |
| Disk | 25GB+ SSD |
| Swap | 1-2GB, useful on small VPS instances |
| Firewall | Open only SSH plus HTTP/HTTPS through your reverse proxy |

## Files To Copy

From your local machine, copy the repository to the server. Either use Git on the VPS:

```bash
ssh deploy@your-vps
git clone https://github.com/YOUR_ACCOUNT/YOUR_REPO.git sequo-api
cd sequo-api
```

Or copy the tracked release files from a verified Git revision:

```bash
git archive --format=tar HEAD | ssh deploy@your-vps 'mkdir -p /opt/sequo-api && tar -xf - -C /opt/sequo-api'
ssh deploy@your-vps
cd /opt/sequo-api
```

## Environment File

Create the production `.env` from the template:

```bash
cp .env.example .env
chmod 600 .env
```

Edit `.env` and replace every `replace_with...` value. Production startup guardrails intentionally reject placeholders, local URLs, weak/default secrets, wildcard CORS, and H2.

Important values:

| Variable | Notes |
| --- | --- |
| `SPRING_PROFILES_ACTIVE` | Keep as `prod` for VPS deployment. |
| `SEQUO_DELIVERY_AUTOMATIC_DISPATCH_ENABLED` | Defaults to `true` for the production API profile and `false` for staging, demo and local runs. Set `false` to pause automatic dispatch. |
| `SEQUO_API_BIND` | Defaults to `127.0.0.1` for the TLS reverse proxy on the same host. The production CI job pins this value. |
| `SEQUO_API_PORT` | Host port for the API, default `8080`. |
| `POSTGRES_PASSWORD` | Use a unique random password. |
| `JWT_SECRET` | At least 32 random characters. |
| `NOTIFICATION_TOKEN_ENCRYPTION_SECRET` | At least 32 random characters. |
| `ADMIN_CODE_ENCRYPTION_SECRET` | Required explicit admin-login code encryption key, at least 32 non-default characters, distinct from JWT and notification secrets. Retain the environment's existing approved key; see continuity below. |
| `CORS_ALLOWED_ORIGINS` | Comma-separated explicit HTTPS origins, no wildcards. |
| `SEQUO_ALLOW_DEV_DEFAULTS` | Allowed only for isolated Docker development and CI. The production, staging and demo profiles refuse to start with this flag enabled. |
| `API_MEMORY_LIMIT` | Defaults to `1536m`. |
| `POSTGRES_MEMORY_LIMIT` | Defaults to `1536m`. |
| `JAVA_TOOL_OPTIONS` | Defaults to `-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom`. |
| `JAVA_OPTS` | Optional extra JVM flags appended by the image entrypoint. |

For a new environment with no dependent records, provision approved strong secrets through the custodian's protected process. Do not generate replacement keys for an existing environment merely to pass startup. A local provisioning example (not executed by this document) is:

```bash
openssl rand -base64 48
```

### Automatic delivery dispatch

The API looks for ready packages on paid orders, with a 60-second delay between scans by default. The next scan can pick up a newly ready package. The API selects an eligible rider using the existing dispatch rules and sends the first offer through the Rider app’s mission list. Push delivery uses the configured notification workers.

Missions waiting for an eligible rider stay unassigned and can be retried on later scans. Staff can assign, reassign and offer deliveries in Sequo Admin. Declines, releases and expired offers follow the existing Admin recovery and reassignment actions. The final leg for a sealed consolidation package follows its own dispatch workflow.

To exercise automatic dispatch in isolated staging, set `SEQUO_DELIVERY_AUTOMATIC_DISPATCH_ENABLED=true` in the file supplied by `SEQUO_STAGING_ENV_FILE`. `SEQUO_DELIVERY_AUTOMATIC_DISPATCH_LIMIT` defaults to 50 and is bounded to 1 through 200 per scan. `SEQUO_DELIVERY_AUTOMATIC_DISPATCH_FIXED_DELAY_MS` controls the delay between scans.

### Admin-login encryption key continuity

`ADMIN_CODE_ENCRYPTION_SECRET` binds `sequo.admin-auth.code-encryption-secret`. Strict startup checks reject an absent, short, tracked development/default/placeholder key or one reused from JWT/notification encryption. Deployed profiles require explicit credentials and reject the development-default allowance, debug and trace flags, and web diagnostic exposure. The optional `application-secret.properties` import is for local app runs.

This closes the source/configuration-coverage part of [Task29 O-SEC](docs/TASK29_OPEN_ITEMS.md#o-sec) in a new build; the frozen Task28/29 candidate is unchanged. Remote values, pending encrypted-code continuity and normal staff-login acceptance remain unverified. Before activation the appointed maintainer and security custodian must privately inventory the **effective existing admin-code key** and pending encrypted codes. If the key is already approved and meets the checks, supply the same value explicitly; do not replace it. If it is missing, unsafe or shared, keep activation blocked until an approved cutover/recovery plan resolves pending codes and verifies normal staff login on a disposable restore. Record only nonsecret evidence references in the deployment record.

No encryption version, AES key derivation, stored ciphertext, runtime key or remote configuration is changed by the guard. JWT and notification keys have their own consumers; the notification key also protects FCM tokens and derives relay/return credentials. Do not rotate those to make keys distinct without their separate continuity plan. See [the existing handoff key inventory](docs/TASK29_OPERATIONS_HANDOFF.md#key-continuity-and-open-security-item).

## Reverse Proxy

The Compose file publishes the API on `127.0.0.1:8080` by default. Keep the existing TLS reverse proxy as the public entry point.

```text
https://api.sequoservice.com -> http://127.0.0.1:8080
```

Set `CORS_ALLOWED_ORIGINS` to the public HTTPS origins used by your frontend/admin apps.

In the existing HTTPS Caddy site block for `api.sequoservice.com`, set HSTS where TLS terminates:

```caddyfile
header >Strict-Transport-Security "max-age=31536000"
```

Keep the current routes and upstreams. The deferred header sets a single host policy after the upstream response. Validate the edge configuration before applying it, then check the HTTPS response headers and the HTTP-to-HTTPS redirect. Add `includeSubDomains` or preload only after reviewing all affected hosts. The upstream loopback health check still uses HTTP. [Caddy header directive](https://caddyserver.com/docs/caddyfile/directives/header) · [HSTS reference](https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Strict-Transport-Security)

Rate limits use the direct peer address by default. To apply separate network budgets to clients behind Caddy, set `SEQUO_RATE_LIMIT_TRUSTED_PROXIES` to the exact comma-separated proxy IP addresses observed by the API. Add the directive below inside the existing API `reverse_proxy` block.

```caddyfile
header_up X-Sequo-Client-IP {client_ip}
```

Caddy must overwrite this header on every public path to the API. Keep the upstream private and `server.forward-headers-strategy` set to `none`. When Caddy is behind another proxy, configure Caddy's trusted proxy ranges before using `{client_ip}`. The API accepts a single IP literal from an allowlisted proxy and otherwise uses its direct peer. Buckets are independent per API instance. [Caddy reverse proxy headers](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy#headers) · [Caddy trusted proxies](https://caddyserver.com/docs/caddyfile/options#trusted-proxies)

API JSON request bodies are limited to 256 KiB. Payment webhooks accept up to 64 KiB, and the existing multipart limits apply to photo uploads. Clients receive HTTP 413 for bodies over the limit and HTTP 429 with `Retry-After` when a rate budget is exhausted.

## Build And Start

Build and start the stack:

```bash
docker compose up -d --build
```

Check status:

```bash
docker compose ps
docker compose logs -f api
```

Use the readiness probe to check that the API can serve traffic and validate a connection from its database pool. It returns HTTP 503 when the app or database is unavailable. The DB check gives the caller at most two seconds and shares work between overlapping probes. Use the liveness probe to check that the API process is responsive independently of the database. Both probes return an aggregate status. The root health endpoint also lists the probe names.

```bash
curl --max-time 5 http://127.0.0.1:8080/actuator/health/readiness
curl --max-time 5 http://127.0.0.1:8080/actuator/health/liveness
```

From an external device, verify public TLS and HSTS:

```bash
curl -i https://api.sequoservice.com/actuator/health
curl -I http://api.sequoservice.com/actuator/health
```

## Updates

Normal production updates are handled by GitHub Actions after a successful push to `main`.
The workflow SSHs to the VPS, updates the checkout, rebuilds the Compose stack, and runs health checks.

Manual updates should be used only for debugging or if GitHub Actions is unavailable:

```bash
git pull
docker compose up -d --build
docker compose ps
```

Compose keeps PostgreSQL data in the named volume `sequo-api_postgres-data` unless you explicitly remove volumes.

## Flyway Migration Safety

Once a database has applied a Flyway migration, treat that migration file as immutable.
Do not edit, delete, rename, or squash applied migration files. Add a new `V<number>__description.sql` file instead.

Flyway compares checksums at startup. If an already-applied migration changes, the API fails to start with a checksum mismatch.

## Backup And Restore

Create a database backup:

```bash
docker compose exec -T postgres sh -c 'pg_dump -U "$POSTGRES_USER" "$POSTGRES_DB"' > sequo-backup.sql
```

Restore into an empty database:

```bash
cat sequo-backup.sql | docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" "$POSTGRES_DB"'
```

## Useful Commands

Stop the stack:

```bash
docker compose down
```

Restart only the API:

```bash
docker compose up -d --build api
```

View recent logs:

```bash
docker compose logs --tail=200 api
docker compose logs --tail=200 postgres
```

Open Adminer only when needed:

```bash
docker compose --profile tools up -d adminer
```

Adminer binds to `127.0.0.1:8081` by default. Use an SSH tunnel instead of exposing it publicly.

## Memory Notes For 4GB VPS

The default production budget leaves room for the OS and reverse proxy:

| Component | Limit |
| --- | --- |
| API container | `1536m` |
| PostgreSQL container | `1536m` |
| API Java heap | Up to 75% of the API container limit |
| Remaining memory | OS, Docker, reverse proxy, filesystem cache |

If the VPS is under memory pressure, lower `API_MEMORY_LIMIT` or `POSTGRES_MEMORY_LIMIT` in `.env`, then run:

```bash
docker compose up -d
```
