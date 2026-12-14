# Installing Cerberus with Docker Compose

Single-host deployment: Cerberus (Tomcat) + MySQL 8, authenticated through Keycloak, with persistent volumes.
Good for evaluation, a team server or a small production. For several nodes, see the Helm chart (`helm/`).

Two modes, selected by one line in `.env`:

| Mode | Use it when | Containers |
|---|---|---|
| **A. Bundled Keycloak** | Evaluation, or you have no Keycloak | `cerberus`, `database`, `keycloak` |
| **B. Your Keycloak** | Your organisation already runs Keycloak | `cerberus`, `database` |

> **Status**: tested end to end on Docker Desktop (macOS): start-up, OIDC login, roles, database initialisation,
> logout. Mode A with the bundled Keycloak 26.8, and mode B against a separate Keycloak 26.8 (realm prepared with the
> partial import of the Keycloak guide; users with realm roles, with client roles, and without any role). Plain HTTP
> only: the reverse proxy / TLS and private CA cases were not tested yet.

## Prerequisites

| | Minimum |
|---|---|
| Docker Engine | 24+ with the Compose plugin (`docker compose version`) |
| CPU / RAM | 2 vCPU / 4 GB (mode A: 5 GB). The Cerberus JVM is capped at 1 GB by default |
| Disk | 10 GB + room for execution media (screenshots, files), which grow with usage |
| Network | Outbound access to Docker Hub and `quay.io` (or your private registry); inbound to Cerberus (and to Keycloak in mode A) |

## Quick start, mode A: bundled Keycloak

```bash
cd docs/install/docker-compose
cp .env.example .env        # then replace every "change-me" value
docker compose up -d
docker compose logs -f cerberus keycloak
```

1. Wait about a minute for Keycloak and Tomcat to start (`docker compose ps`).
2. Open <http://localhost:8080/>: you are redirected to Keycloak.
3. Log in with user `admin` and the value of `CERBERUS_ADMIN_PASSWORD`.
4. **Initialise the database** (first start only): the database is empty and is *not* created automatically.
   Open **Administration > Database Maintenance** and click the apply button; repeat until the page reports the
   database is up to date (the first run applies most of the ~1950 steps, the last ones may need extra clicks).
5. The Keycloak console is on <http://keycloak.localtest.me:8081/> (user `admin`, password `KEYCLOAK_ADMIN_PASSWORD`).

`keycloak.localtest.me` is a public DNS name that resolves to `127.0.0.1`. Keycloak has to be reachable under
the same URL from your browser and from the Cerberus container; the compose file maps that name to the Docker
host for the container. Without internet access to resolve it, add `127.0.0.1 keycloak.localtest.me` to your
`hosts` file, or pick another name in `KEYCLOAK_HOST`.

The bundled Keycloak runs in `start-dev` mode (embedded database, plain HTTP): **evaluation only**.
For production use your own Keycloak (mode B) or harden this one (see *Going to production*).

## Quick start, mode B: your own Keycloak

1. Ask the Keycloak administrator to prepare a client and the roles: give them
   [`../keycloak-existing.md`](../keycloak-existing.md). You get back a client secret.
2. Configure the compose:

   ```bash
   cd docs/install/docker-compose
   cp .env.example .env
   ```

   In `.env`:
   - switch `COMPOSE_FILE` to `docker-compose.yml` only (comment the other line);
   - set `KEYCLOAK_URL` (e.g. `https://sso.example.com`, no `/auth`), `KEYCLOAK_REALM`, `KEYCLOAK_CLIENT`
     and `KEYCLOAK_CLIENT_SECRET`;
   - set both database passwords. Ignore the "bundled Keycloak only" section.
3. `docker compose up -d`, then open Cerberus at the URL registered in the client.

If login fails, the troubleshooting table in the Keycloak guide covers the usual causes (redirect URI,
roles, private CA, proxy).

## What gets created

| Element | Role | Mode |
|---|---|---|
| `database` | MySQL 8, not exposed on the host | A, B |
| `cerberus` | The application, port `CERBERUS_PORT` (default 8080) | A, B |
| `keycloak` | Keycloak, port `KEYCLOAK_PORT` (default 8081), realm `Cerberus` imported at first start | A |
| volume `db-data` | Database files | A, B |
| volume `media` | Execution media, mounted on `/opt/CerberusMedias/` | A, B |
| volume `keycloak-data` | Keycloak data (realm, users) | A |

## First configuration

In **Administration > Parameters**, set the mandatory ones:

- `cerberus_exeautomedia_path`, `cerberus_exemanualmedia_path`, `cerberus_applicationobject_path`:
  folders under `/opt/CerberusMedias/` (e.g. `/opt/CerberusMedias/exeauto/`), so they land in the `media` volume.
- `cerberus_url`: the URL users use to reach Cerberus (used by the queue and email notifications).

## Security checklist

- Replace **every** `change-me` value in `.env` before the first start. MySQL and the Keycloak realm import only
  read them when their volume is empty; changing them afterwards has no effect.
- Never commit `.env`.
- Port 3306 is not published. Keep it that way.
- Put a reverse proxy with TLS in front of Cerberus (Traefik, nginx, Caddy). It must send `X-Forwarded-Proto`,
  `X-Forwarded-Host` and `X-Forwarded-Port` (see the nginx example in the Keycloak guide), and the Keycloak client
  must register the HTTPS URL. In mode A also set `CERBERUS_PUBLIC_URL` to that URL **before the first start**.
- Use the Keycloak role assignment to limit who can do what; users without any of the 12 roles get no right.

### Going to production with the bundled Keycloak

`start-dev` is not meant for production. At minimum: run Keycloak with `start` behind TLS, with an external
PostgreSQL, a fixed hostname, and change the temporary administrator. See the Keycloak documentation
("Configuring Keycloak for production"). *(a ready-to-use production variant is not provided yet)*

## Operations

All commands are run from this folder. `COMPOSE_FILE` in `.env` makes them apply to the right mode.

### Pin the versions
Set `CERBERUS_VERSION` (and `KEYCLOAK_VERSION` in mode A) in `.env` to explicit tags. Avoid moving tags
(`latest`, `*-SNAPSHOT`) in production.

### Backup

```bash
# database (consistent snapshot, no downtime)
docker compose exec -T database sh -c 'mysqldump --single-transaction -uroot -p"$MYSQL_ROOT_PASSWORD" cerberus' > cerberus-$(date +%F).sql

# execution media
docker compose exec -T cerberus tar czf - -C /opt/CerberusMedias . > media-$(date +%F).tgz
```

Mode A: the Keycloak data (users, realm) lives in the `keycloak-data` volume and is not covered by the commands
above. Export the realm from the Keycloak console (Realm settings > Action > Partial export) or back up the volume.
Mode B: your Keycloak is backed up by its own administrators.

### Restore

```bash
docker compose exec -T database sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" cerberus' < cerberus-YYYY-MM-DD.sql
```

### Upgrade

1. Back up (above).
2. Change `CERBERUS_VERSION` in `.env`.
3. `docker compose pull && docker compose up -d`
4. Apply the database update: Administration > Database Maintenance.

Rollback: restore the backup taken at step 1 **and** go back to the previous `CERBERUS_VERSION`
(database migrations are not reversible).

### Logs and health

```bash
docker compose ps
docker compose logs --tail=200 cerberus
```

### Stop / remove

```bash
docker compose down        # keeps data
docker compose down -v     # DELETES database, media and (mode A) Keycloak data
```

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `set DB_PASSWORD in .env` (or another `set ... in .env`) | `.env` is missing or incomplete: `cp .env.example .env` and fill it |
| Errors such as `Table 'cerberus.invariant' doesn't exist` in the logs, empty pages | The database is not initialised yet: Administration > Database Maintenance (see quick start). The same errors appear in the logs before this step, this is expected |
| `Access denied for user 'cerberus'` | The password was changed after the first start. Reset the volume (`down -v`) or change it inside MySQL |
| Port already in use | Change `CERBERUS_PORT` / `KEYCLOAK_PORT` in `.env` |
| Keycloak: `Invalid parameter: redirect_uri` | `CERBERUS_PUBLIC_URL` (mode A, before first start) or the client's redirect URI (mode B) differs from the URL in the browser |
| Login loops or fails after the Keycloak page | The Cerberus container cannot reach `KEYCLOAK_URL`, or the client secret differs between `.env` and Keycloak |
| Logged in but pages answer 403 | The user has none of the 12 Cerberus roles, or the roles are not in the **ID token** (client mapper missing, see the Keycloak guide) |
| Pull fails behind a corporate proxy | Configure the Docker daemon proxy or use a private registry mirror |

More cases (private CA, outbound proxy, issuer mismatch): [`../keycloak-existing.md`](../keycloak-existing.md).

## Variants

- Selenium grid for execution: `docker/compositions/cerberus-tomcat-mysql/docker-compose-with-selenium.yml`.
- Older compositions in `docker/compositions/` target Cerberus 5.x and run without authentication; prefer this folder.
