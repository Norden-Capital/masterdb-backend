# masterdb-backend
Backend for MasterDB, handling email validation, bounce management, deduplication, suppression lists, and contact segmentation.

## Build & run

Stack: Spring Boot 4.1.2, Java 21, Maven (wrapper included), PostgreSQL 16 + Flyway.

### Build and test

No Docker needed: the tests start an embedded PostgreSQL 16 and run Flyway against it.

```bash
./mvnw clean verify
```

### Run locally

Start Postgres (and optionally pgAdmin) with Docker, then the app on the host:

```bash
docker compose up -d db          # Postgres on 127.0.0.1:5432
./mvnw spring-boot:run           # API on http://localhost:8080 (profile "local")
curl http://localhost:8080/actuator/health
```

`docker compose up -d pgadmin` opens pgAdmin on http://localhost:5050 (local only).

### API docs (local only)

Swagger UI and the OpenAPI JSON are **off by default and always off on the server**
(`docker-compose.yml` sets `APP_DOCS_ENABLED=false`). There, every docs path answers
`404` with the normal error body, as if it did not exist.

`./mvnw spring-boot:run` starts with the `local` profile (`application-local.yml`, set in
`pom.xml` as `spring-boot.run.profiles`), which switches them on:

| What | URL |
| --- | --- |
| Swagger UI | http://localhost:8080/api/docs |
| OpenAPI JSON | http://localhost:8080/api/v3/api-docs |

Running the jar some other way (IDE, `java -jar`): add the profile
(`--spring.profiles.active=local`) or set `APP_DOCS_ENABLED=true`.

### Configuration

| Variable | Default (local dev only) |
| --- | --- |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/masterdb` |
| `SPRING_DATASOURCE_USERNAME` | `masterdb` |
| `SPRING_DATASOURCE_PASSWORD` | `masterdb-local-dev` |
| `APP_DOCS_ENABLED` | `false` (`true` in the `local` profile) |
| `APP_CORS_ALLOWED_ORIGINS` | `https://db.nordencapital.ca` (the `local` profile adds `http://localhost:3000`) |
| `BOOTSTRAP_OWNER_EMAIL`, `BOOTSTRAP_OWNER_PASSWORD`, `BOOTSTRAP_OWNER_NAME` | none, optional: the first account (see "Users & owner bootstrap"). Unset = no account and a warning |
| `ENCRYPTION_KEY` | none: **required in production** (64 hex characters; encrypts 2FA secrets; the app refuses to start without it). In the `local` profile, unset = a random key per run. **Never change it once set** |
| `RESEND_API_KEY` | none, optional: emails (invitations, password resets) through Resend. Unset = the app runs and every email is a WARN line instead. The `local` profile and the tests never send |
| `NAMECHEAP_CLIENT_IP` | `147.93.4.107`: the server's public IPv4, sent as `ClientIp` on every Namecheap call; must be whitelisted in Namecheap |
| `NAMECHEAP_API_URL` | `https://api.namecheap.com/xml.response` (tests point it at a local fake) |
| `APP_DNS_RESOLVERS` | `1.1.1.1,8.8.8.8`: public resolvers the DNS health checks ask |
| `APP_DNSBL_RESOLVERS` | empty = the server's own resolver: used only for blocklist (DNSBL) lookups in server health (Spamhaus refuses public resolvers) |
| `APP_MAIL_FROM` | `MasterDB <no-reply@nordencapital.ca>` (the domain is verified in Resend) |
| `APP_FRONTEND_URL` | `https://db.nordencapital.ca` (`local`: `http://localhost:3000`): the website, for links in emails |
| `APP_AUTH_SESSION_IDLE_TIMEOUT`, `APP_AUTH_SESSION_ABSOLUTE_TIMEOUT` | `12h`, `7d` (see "Authentication") |
| `APP_AUTH_LOCKOUT_MAX_ATTEMPTS`, `APP_AUTH_LOCKOUT_DURATION` | `5`, `15m` |
| `APP_AUTH_RATE_LIMIT_PER_MINUTE`, `APP_AUTH_RATE_LIMIT_PER_HOUR` | `10`, `50` login attempts per client address |

### Who may call the API (proxy secret removed for now)

The browser calls `/api/...` on the website, whose server (the Route Handler
`app/api/[...path]/route.ts` in masterdb-frontend) forwards the request here.

**Removed 2026-11-10, at the owner's request, while the app is being built:** the
`X-Proxy-Secret` check that let only the website's server call this API. Anyone who
knows the address can call it directly; endpoints that need a session still need one,
and CORS still stops other websites' pages from calling it from a visitor's browser.
Put it back before go-live (todo.txt): commit `a9cc93c` has the last version of
`ProxySecretFilter`, its tests and the deploy wiring.

### Users & owner bootstrap

People who sign in live in `users` (`V1__users.sql`, code in `auth/`). Login and
sessions: see "Authentication". 2FA, permissions and invites come later, each with its
own migration.

| Column | Rule |
| --- | --- |
| `id` | bigint identity, internal only (joins). Never in the API |
| `public_id` | random uuid: the only id the API ever shows |
| `email` | stored trimmed + lowercased; unique index on `lower(email)`, so `Jane@X.com` and `jane@x.com` can never both exist, even when written by hand in SQL. Chosen over `citext`: no extension to install, and Hibernate's schema validation understands varchar |
| `full_name` | required |
| `password_hash` | `{bcrypt}$2a$12$...`; null only while invited. An `ACTIVE` account must have one (check constraint) |
| `status` | `ACTIVE` / `INVITED` / `DISABLED` (check constraint) |
| `is_owner` | at most one row, by a partial unique index; the Owner must be `ACTIVE`. The Owner sees everything; other people will get per-user grants (modules × actions) in a separate table |
| `failed_login_attempts`, `locked_until`, `last_login_at` | for the login step |
| `created_at`, `updated_at` | timestamptz, `Instant` in Java |

**Passwords** (`auth/password/PasswordConfig`): a `DelegatingPasswordEncoder` whose default is BCrypt
cost 12: every hash starts with `{bcrypt}`, so a stronger algorithm (Argon2id) can be
added later and old hashes keep working. BCrypt over Argon2id for now: no extra
BouncyCastle dependency and no per-login memory budget to tune next to Postgres, for a
few staff accounts that also have mandatory 2FA. BCrypt uses at most 72 bytes of a
password. A hash with an unknown prefix never matches (no exception).

**The first Owner** (`auth/bootstrap/OwnerBootstrap`) is created at startup when **all**
of these hold:
- the `users` table is empty (otherwise the only log line is `bootstrap skipped: users exist`, and the variables are ignored for good);
- `BOOTSTRAP_OWNER_EMAIL` and `BOOTSTRAP_OWNER_PASSWORD` are set (otherwise a WARN line and no account; there is **no default password**);
- the email looks valid and the password has at least 14 characters (and at most 72 bytes); otherwise an ERROR line and no account.

`BOOTSTRAP_OWNER_NAME` is optional (default `Owner`). The account is `ACTIVE` and the
Owner. It runs in one transaction behind a Postgres advisory lock, so two instances
starting together create one Owner; the unique indexes back that up. The password is
never logged; the email only masked: `owner created: j***@nordencapital.ca (id <uuid>)`.

On the server the three values are GitHub secrets that the deploy writes to
`/opt/masterdb/.env` (single-quoted, so the deploy refuses values containing `'`, `\`
or a line break) and `docker-compose.yml` passes to the container. They are optional:
unlike `ENCRYPTION_KEY`, an empty value does not stop the deploy, because the password
secret should be deleted once the Owner exists. After that, the next deploy removes it
from the server's `.env` too.

Locally: set the three variables before `./mvnw spring-boot:run` against an empty local
database (`docker compose up -d db`), or create nothing and see the warning.

Schema changes go in `src/main/resources/db/migration` as Flyway scripts
(`V1__description.sql`, ...). Hibernate only validates the schema.

### Authentication

Login, logout and sessions (M1.2) and mandatory two-factor sign-in (M1.3): Spring
Security, stateless, with our own session cookie.

#### Endpoints

| Call | Open? | Answer |
| --- | --- | --- |
| `POST /api/v1/auth/login` `{email, password}` | yes | 200 `{"state":"TWO_FACTOR_REQUIRED"}` or `{"state":"TWO_FACTOR_SETUP_REQUIRED"}` + `Set-Cookie: md_preauth=...`. **Never a session by itself.** Failures: see below |
| `POST /api/v1/auth/login/2fa` `{code}` | `md_preauth` | an authenticator code or a recovery code → 200 `{"state":"AUTHENTICATED","user":{publicId,email,fullName,isOwner,permissions,workspace,workspaces}}` + `Set-Cookie: md_session=...` |
| `POST /api/v1/auth/2fa/setup` | `md_preauth` (setup step) | 200 `{secret, otpauthUri, issuer, account}`: the QR code's content (`otpauth://totp/MasterDB:<email>?...`). Again = a new secret |
| `POST /api/v1/auth/2fa/setup/confirm` `{code}` | `md_preauth` (setup step) | the first code from the app → 200 `{"state":"AUTHENTICATED","user":{...},"recoveryCodes":[10 codes]}` + `md_session`. The codes are shown **this once** |
| `POST /api/v1/auth/logout` | session | 204, the session is revoked and the cookie deleted (`Max-Age=0`) |
| `GET /api/v1/auth/me` | session | 200 `{publicId,email,fullName,isOwner,permissions,workspace,workspaces,preferences}`: `workspace` = the one this sign-in works in (left out when none), `workspaces` = every one the user may use (see "Workspaces") |

**Everything else needs a session (fail closed)**, except `GET /api/v1/status`,
`/actuator/health`, the API docs paths (404 unless docs are on) and `/error`. So an
endpoint added later is protected unless `web/security/SecurityConfig` opens it on
purpose. Without a session: 401 `UNAUTHENTICATED` (a cookie that did not work is deleted
in the same answer); signed in but not allowed: 403 `FORBIDDEN` (used from M1.4 on). Even
unknown routes answer 401 to signed-out callers.

#### Two-factor (M1.3)

- **Mandatory for everyone.** A right password opens a *login challenge*
  (`login_challenges`, `V3__two_factor.sql`): token in the cookie `md_preauth`
  (`HttpOnly; Secure; SameSite=Strict; Path=/api/v1/auth; Max-Age=600`), SHA-256 in the
  DB, 10 minutes, 5 wrong codes, single use. Only the code starts the session.
- **First sign-in without 2FA** (the Owner after the first deploy, every invited user):
  `TWO_FACTOR_SETUP_REQUIRED` → `/2fa/setup` (QR) → `/2fa/setup/confirm` with the first
  code → signed in, with 10 recovery codes (`xxxxx-xxxxx`), shown once.
- **TOTP** (RFC 6238, SHA1, 6 digits, 30 s; Google Authenticator, 1Password, ...):
  ±1 step of drift; **each step is accepted once** (`users.totp_last_used_step`), so a
  code cannot be replayed.
- **At rest:** the secret AES-256-GCM encrypted with `ENCRYPTION_KEY`
  (`crypto/SecretCipher`, bound to the user id); recovery codes as HMAC-SHA256 with a key
  derived from `ENCRYPTION_KEY`, so a database copy alone cannot brute-force them.
- **Guessing:** wrong codes count against the same 5-strikes account lock as wrong
  passwords, and a right password alone does **not** reset that count (only a full
  sign-in does). Code attempts have their own per-address rate limit (10/min, 50/h).
- Errors: 401 `INVALID_TWO_FACTOR_CODE` (wrong or reused code), 401
  `LOGIN_CHALLENGE_INVALID` (no, expired or used-up challenge: sign in again), 429
  `ACCOUNT_LOCKED`, 429 `RATE_LIMITED`.
- **`ENCRYPTION_KEY` must never change** once 2FA is in use: every enrolled authenticator
  would stop working (then reset everyone's 2FA, M1.5).

#### Roles: Owner and Admin (module 1)

There are **two roles**. The **Owner** (`users.is_owner`, exactly one) can do everything,
in every workspace. **Every other user is an Admin**: the Owner ticks, per Admin, which
modules and actions it may use (the grid below) and which workspaces it may work in (see
"Workspaces"). The old Viewer / Operator / Admin presets are gone; the editor keeps one
shortcut, **Full access** (`FULL_ACCESS`), which ticks everything that can be granted (never
the Owner-only activity log and backups). Who may edit an Admin's permissions is unchanged
(`USERS:EDIT`); who may use which workspace is set by the Owner only.

#### Permissions (M1.4)

Per-user grants on **module × action**, a permission is written `MODULE:ACTION`
(`CONTACTS:EXPORT`). Table `user_permissions` (`V4__user_permissions.sql`).

| Module | Actions |
| --- | --- |
| `DASHBOARD` | VIEW (added in M2, `V7__dashboard_permission.sql`: existing non-owner accounts got it) |
| `CONTACTS` | VIEW, CREATE, EDIT, DELETE, EXPORT, IMPORT (IMPORT = Contacts → Import, `V34`: whoever had the retired `IMPORT_REVIEW` got it, with VIEW) |
| `SEGMENTS` | VIEW, CREATE, EDIT, DELETE, EXPORT |
| `IMPORT_REVIEW` | **Retired** in `V34` (held rows moved from Lists to Contacts → Import): not grantable, its rows became `CONTACTS:IMPORT` and were deleted |
| `SUPPRESSION` | **Retired** in `V27` (never used; replaced by `DO_NOT_EMAIL`): not grantable, its rows were deleted |
| `VALIDATION` | VIEW, RUN, EXPORT, DELETE |
| `SERVERS` | VIEW, CREATE, EDIT, DELETE, RUN (`V12__servers.sql`; replaced the unused `VALIDATION_SERVERS`, whose grants moved over) |
| `MTA` | VIEW, CREATE, EDIT, DELETE, RUN (`V12__servers.sql`; nobody gets it automatically) |
| `USERS` | VIEW, CREATE, EDIT, DELETE |
| `ACTIVITY_LOG`, `BACKUPS` | **Not grantable** (Administration, Owner only since `V23`). Still in the enum so old rows read, but old rows give nothing and the catalogue, templates and editor leave them out (400 if sent) |
| `SETTINGS` | VIEW, EDIT |
| `DNS` | VIEW, CREATE, EDIT, DELETE, RUN (`V8__dns_namecheap_account.sql`; nobody gets it automatically) |
| `LISTS` | VIEW, CREATE, EDIT, DELETE, EXPORT, RUN (`V19__lists.sql`; whoever had a `CONTACTS` action got the same `LISTS` action, since the Lists page used the Contacts permission before) |
| `BRANDS` | VIEW, CREATE, EDIT (`V25`; nobody gets it automatically) |
| `CONSENT` | VIEW (wordings), CREATE (add a wording version, record an opt-in) (`V27`; nobody gets it automatically) |
| `DO_NOT_EMAIL` | VIEW (the page), CREATE (block), DELETE (remove a business/brand block), EXPORT (CSV) (`V27`; nobody gets it automatically). Removing a **global** block is the Owner's alone |

- **The Owner holds every permission** and needs no rows.
- **Administration is Owner only:** the activity log and Backups (`@OwnerOnly` on the
  controller) answer 403 `FORBIDDEN` to everyone else, whatever they were granted.
- Any action on a module implies its VIEW (saved with it).
- Controllers declare `@RequiresPermission(module = ..., action = ...)`; without it the
  answer is 403 `FORBIDDEN` (signed out stays 401). Changes apply on the next request.
- `GET /api/v1/auth/me` returns `permissions` (effective, sorted) so the UI can hide what
  the user cannot do. `GET /api/v1/permissions/catalogue` lists modules, actions and the
  one preset **Full access** (`FULL_ACCESS`: it only fills the editor; nothing links a user
  to a template).

#### Workspaces (module 1)

One workspace per business (`V24__workspaces.sql`): **Loans**, **Travel**, **Web services**
to start with. The Owner can rename them and add more; a delete is refused (409
`WORKSPACE_IN_USE`) while a workspace still holds lists, validation jobs or single checks,
and the last workspace can't be deleted. Everything that existed before V24 moved into
**Loans**, and every existing Admin was given Loans.

| Per workspace (`workspace_id`) | Shared by all workspaces |
| --- | --- |
| lists and their parts, members, uploads and imports; validation jobs, their results and exports; single checks and their history; list status; the dashboard's list and validation numbers | users, sign-in, sessions, permissions; **contacts** (one person = one row, unique normalised email: a list in each workspace points to the same contact); servers, MTA, DNS, Namecheap accounts, pacing; the Owner-only activity log and backups |

- **Who sees what.** The Owner sees every workspace (no rows needed). An Admin sees only
  the workspaces in `user_workspaces`, set by the Owner on the user's page.
- **How the API knows the workspace: on the session, not in a header.** The workspace a
  sign-in works in is stored on its row (`user_sessions.workspace_id`). The browser sends
  nothing extra: every request already looks its session up, and at that moment the API
  re-reads the workspaces the user may use. If the session's workspace is not (or no
  longer) one of them, the request has **no** workspace. Chosen this way so that a page
  can't simply claim another workspace, and a workspace the Owner takes away is gone on the
  very next request. One sign-in = one workspace: two browser tabs of the same sign-in
  share it (switching in one switches both).
- **The check.** Per-workspace controllers carry `@WorkspaceScoped`: without a usable
  workspace the answer is 403 `WORKSPACE_REQUIRED` (choose one). Services then read and
  write only the current workspace's rows (`workspace/CurrentWorkspace`). A list, job or
  check asked for by its id from **another** workspace answers 403 `FORBIDDEN` when the
  user may not use that workspace, and 404 when it may (it is just not the current one).
  A bulk delete only ever reaches the current workspace. The "already in other lists"
  number of an import counts only the same workspace's lists.
- **After sign-in** the session starts in the workspace used last (`users.last_workspace_id`),
  or the first one the user may use, or none. The website lets the user choose when there
  are several (`workspace` from `/me` preselected) and skips the choice when there is one.
- **Activity log:** every entry notes the workspace it happened in
  (`workspace_public_id`, `workspace_name`; empty outside a workspace, e.g. sign-in).
  Background work (imports, finished jobs) notes the workspace of its list or job.
- **Later modules** (not built yet) follow the same rule: brands, segments and campaigns get
  `workspace_id NOT NULL REFERENCES workspaces (id)`; unsubscribes are per workspace
  `(workspace_id, contact_id)`; hard bounces and complaints are global blocks keyed on
  `contact_id` alone, so they apply in every workspace.

| Call | Who | What |
| --- | --- | --- |
| `GET /api/v1/workspaces` | signed in | the workspaces I may use, in order: `{publicId, name, current, lists, validationJobs, singleChecks, brands}` |
| `POST /api/v1/workspaces/current` `{workspaceId}` | signed in | switch this sign-in (remembered for the next sign-in); 403 if I may not use it. Logged `WORKSPACE_SWITCHED` |
| `POST /api/v1/workspaces` `{name}` | Owner | add (1–80 characters, unique ignoring case) → 201. `WORKSPACE_CREATED` |
| `PATCH /api/v1/workspaces/{id}` `{name}` | Owner | rename. `WORKSPACE_RENAMED` |
| `DELETE /api/v1/workspaces/{id}` | Owner | 204; 409 `WORKSPACE_IN_USE` with data (lists, jobs, checks or brands), 409 `CONFLICT` for the last one. `WORKSPACE_DELETED` |
| `GET /api/v1/users/{id}/workspaces` | `USERS:VIEW` | `[{publicId, name}]` a user may use (all for the Owner) |
| `PUT /api/v1/users/{id}/workspaces` `{workspaceIds:[...]}` | Owner | replace an Admin's workspaces (`[]` = none); 400 for the Owner. `USER_WORKSPACES_CHANGED` |

#### DNS management

Namecheap accounts, domains, managed DNS records and DNS health (`dns/` package, V8–V11, V21).

| Call | Permission |
| --- | --- |
| `GET /api/v1/dns/namecheap/account` (never the key, only `apiKeySet`) | DNS:VIEW |
| `PUT` it (key write-only, blank = keep) / `DELETE` it | DNS:EDIT / DNS:DELETE |
| `POST /api/v1/dns/namecheap/account/test` (getList; 200 with `ok` + `code`) | DNS:RUN |
| `GET /api/v1/dns/domains` (`q`, `source`, `expiry`, `health`, `account`, sort) / `GET …/{id}` | DNS:VIEW |
| `POST /api/v1/dns/domains` (by hand) / `GET /api/v1/dns/namecheap/domains` / `POST /api/v1/dns/domains/import` | DNS:CREATE |
| `DELETE /api/v1/dns/domains/{id}` | DNS:DELETE |
| `GET …/{id}/dns-settings`, `…/snapshots`, `…/snapshots/{sid}` | DNS:VIEW |
| `PUT …/{id}/dns-settings`, `GET …/records/preview`, `POST …/records/apply`, `GET …/snapshots/{sid}/restore-preview`, `POST …/snapshots/{sid}/restore` | DNS:EDIT |
| `GET …/{id}/health` / `POST …/{id}/health/check` | DNS:VIEW / DNS:RUN |

- Namecheap failures answer **424** with `NAMECHEAP_IP_NOT_WHITELISTED`, `NAMECHEAP_INVALID_KEY`,
  `NAMECHEAP_ERROR` or `NAMECHEAP_UNREACHABLE` (not 502: every 5xx detail is replaced by a
  generic text, and the user needs the reason). No account = 409 `NAMECHEAP_NOT_CONFIGURED`.
- Writes: `setHosts` replaces every record, so a write is always getHosts → merge (every
  unmanaged record kept) → preview with a `token` → apply with the token (409
  `DNS_CHANGED_SINCE_PREVIEW` if Namecheap changed) → snapshot → setHosts → getHosts to verify.
  Unsafe cases are 409 `DNS_WRITE_REFUSED`.
- Health: daily at 04:15 UTC (`app.dns.health-cron`) for every domain, plus "Re-check".
- **Several Namecheap accounts** (V21, 2026-11-10): `GET/POST /api/v1/dns/namecheap/accounts`,
  `GET/PUT/DELETE …/accounts/{id}`, `POST …/accounts/{id}/test` (VIEW / EDIT / EDIT / DELETE /
  RUN). Each has a unique label, API user (unique per environment), username, write-only key,
  optional client IP (empty = `NAMECHEAP_CLIENT_IP`) and production/sandbox
  (`NAMECHEAP_SANDBOX_API_URL`). V21 turned the single account into the first one, "Namecheap",
  and linked every Namecheap domain to it. The old `/dns/namecheap/account` calls still work on
  the first account until the website moves to the table.
- Each domain is read and written through **its own account** (`namecheapAccount` in the
  domain). Import and `GET /dns/namecheap/domains` take `accountId` (optional with one account).
  `PUT /dns/domains/{id}/account` (DNS:EDIT) links, moves (the account must list the domain) or
  unlinks (`null`). A domain without an account can't be written. Deleting an account in use:
  409 `NAMECHEAP_ACCOUNT_IN_USE` until its domains are moved or unlinked.
- Deleting a domain a server uses (linked, MTA installed for it, or an install queued/running)
  is refused: 409 `DOMAIN_IN_USE` with `servers` ("Used by server X. Unlink it first."), as in the
  old app.

#### Server management

VPS servers reached over SSH, their health, their link to a domain, and the mail server
(MTA) on them (`servers/` package, V12 on). SSH is Apache Mina SSHD (`servers/ssh/`), with
BouncyCastle for ed25519.

**SSH key, never passwords.** MasterDB has ONE ed25519 key pair (`ssh_identity`, made on
the first `GET /api/v1/servers/ssh-key`). The private key is stored in OpenSSH format,
AES-GCM encrypted with `ENCRYPTION_KEY` (context `ssh:identity`), decrypted in memory only to
log in, never returned and never logged. The API shows the public key, its fingerprint and a
one-line command that appends it to `~/.ssh/authorized_keys` on the VPS (idempotent). The
SSH client uses only that key: no passwords, no `~/.ssh/config`, no keys or known_hosts from
the backend's home folder.

**Adding the key with the password, once.** Like the old app, the SSH user's password can be
typed instead of running the command: with Trust (or later with `install-key`), MasterDB logs
in **once** with it, appends its public key to `authorized_keys` (plus `restorecon` on SELinux
systems), then tests the key login. Only after the host key is trusted, so the password can only
reach that server. The password is never stored, logged or echoed (activity
`SERVER_KEY_INSTALLED` says only "password, used once"); every later login uses the key.

**Host keys: trust on first use, then strict.** "Connect" opens a connection only far enough
to read the host key (no login). With no trusted key yet the server becomes `KEY_PENDING`
and the fingerprint is shown once; "Trust" (with that exact fingerprint) pins the full key
and tests the login. After that every connection must present exactly the pinned key; no
prompt is ever shown again. A different key blocks the server (`KEY_CHANGED`, activity
`SERVER_HOST_KEY_CHANGED`, nothing is sent to it) until **the Owner** accepts the new key.
A new IP or SSH port forgets the pinned key. The login test reads `/etc/os-release` and
whether the user is root or has passwordless sudo (needed for the MTA).

| Call | Permission |
| --- | --- |
| `GET /api/v1/servers/ssh-key` → `{publicKey, fingerprint, installCommand, createdAt}` | SERVERS:VIEW |
| `GET /api/v1/servers` (`q` name/IP, `connection`, `expiry` EXPIRED/DAYS_14/DAYS_30; sort name, ip, expiresOn, createdAt, connectionStatus) / `GET …/{id}` | SERVERS:VIEW |
| `POST /api/v1/servers` `{name, ip, sshPort=22, sshUser=root, expiresOn, notes?, domainId?}` → 201 | SERVERS:CREATE |
| `PUT /api/v1/servers/{id}` (same body) | SERVERS:EDIT |
| `DELETE /api/v1/servers/{id}` (MasterDB only; nothing changes on the VPS) | SERVERS:DELETE |
| `POST …/{id}/connect` → `{outcome, message, server}`: KEY_PENDING, CONNECTED, AUTH_FAILED, UNREACHABLE or KEY_CHANGED (always 200) | SERVERS:RUN |
| `POST …/{id}/host-key/trust` `{fingerprint, password?}` (first use only; 409 otherwise) | SERVERS:CREATE |
| `POST …/{id}/install-key` `{password}` (host key already trusted; adds MasterDB's key with a one-time password login) | SERVERS:CREATE |
| `POST …/{id}/host-key/replace` `{fingerprint}` (**Owner only**, only while KEY_CHANGED) | SERVERS:EDIT + Owner |

- Only public IPv4 addresses (`app.servers.allow-private-ips`, true only in the `local`
  profile and the tests); one server per IP + port; one server per domain.
- Errors: 409 `SERVER_HOST_KEY_CHANGED` (blocked), 409 `SERVER_NOT_READY` (no trusted key
  yet), 424 `SSH_FAILED` (unreachable, key refused, timeout; `detail` says which).
- Activity: `SSH_KEY_CREATED`, `SERVER_ADDED`, `SERVER_UPDATED`, `SERVER_DELETED`,
  `SERVER_CONNECTED`, `SERVER_HOST_KEY_TRUSTED`, `SERVER_HOST_KEY_CHANGED`,
  `SERVER_HOST_KEY_REPLACED`, `SERVER_HEALTH_CHECKED`.
- Tests never reach a real server: `testsupport/FakeSshServer` is an embedded Mina SSH
  server on 127.0.0.1 with scripted answers (it never runs a shell).

**Health (job 2, `servers/health/`, V13).** Per check: OK, WARNING, PROBLEM, ERROR
(couldn't tell) or NOT_CHECKED, with the reason; the server's `healthStatus` is PROBLEM, else
ERROR, else WARNING, else OK. Re-check on demand, and every server daily at 04:30 UTC
(`app.servers.health-cron`).

| Check | How |
| --- | --- |
| SSH | logs in with MasterDB's key (one session, which also runs the port 25 test) |
| PORT25 | **on the VPS**, over SSH: bash `/dev/tcp` to `gmail-smtp-in.l.google.com`, `mta5.am0.yahoodns.net`, `outlook-com.olc.protection.outlook.com` port 25, 10 s each; OK on the first `220` greeting |
| PTR | from the backend (public resolvers, like DNS health): reverse DNS of the IP must be the linked domain's mail host |
| DNSBL | from the backend: Spamhaus ZEN, Barracuda, SpamCop, PSBL, UCEPROTECT L1, Mailspike. NXDOMAIN = not listed; 127.0.0.x = listed (Spamhaus codes named: SBL, CSS, XBL, DROP, PBL); 127.255.255.252/254/255 = Spamhaus **refused** the query and anything outside 127/8 = unreadable: both are ERROR, never "clean" |
| EXPIRY | WARNING within 14 days, PROBLEM once past |

| Call | Permission |
| --- | --- |
| `GET /api/v1/servers/{id}/health` → `{serverId, status, checkedAt, checks:[{check, status, detail, found}]}` | SERVERS:VIEW |
| `POST /api/v1/servers/{id}/health/check` (up to ~40 s when port 25 is blocked) | SERVERS:RUN |

The list takes `health` (OK, WARNING, PROBLEM, ERROR, UNCHECKED) and sorts by `healthStatus`.
`APP_DNSBL_RESOLVERS` picks the resolvers for blocklist lookups; empty (default) = the
server's own resolver. Spamhaus refuses public resolvers such as 1.1.1.1 and 8.8.8.8 (and
may refuse a busy shared one): then the DNSBL row says so instead of guessing.

**Domain link and probe identity (job 3, V14).** A server may be linked to one domain (one
server per domain). While linked:
- the domain's **mail IP is the server's IP**: `GET …/dns-settings` returns it as `mailIp` with
  `mailServer {publicId, name, ip}`, a typed `mailIp` is ignored (and comes back when the
  server is unlinked), and the managed records (A, SPF) and DNS health use it;
- the DNS module's **PTR check is on** (`dns/health/PtrExpectations`): the server's IP must
  resolve to its HELO host; server health checks the same;
- the server has a **probe identity** for Validation: `heloHost` and `mailFrom`, set to
  `mail.<domain>` and `postmaster@<domain>` when a domain is linked, editable, always on the
  domain or a host under it.

| Call | Permission |
| --- | --- |
| `PUT /api/v1/servers/{id}/identity` `{heloHost, mailFrom}` (400 off the domain, 409 `SERVER_NOT_READY` without a domain) | SERVERS:EDIT |

Activity: `SERVER_IDENTITY_CHANGED`.

**Install MTA (job 4, `mta/`, V15).** Ported from the old app's MTA plan (`MtaPlans.mtaScript`):
Postfix, Dovecot IMAP and OpenDKIM (selector `mail`, port 8891 milter), plus optional
Roundcube webmail with one mailbox, on Ubuntu 22.04 / 24.04 or AlmaLinux 8 / 9 / 10.

- **A background job in the database** (`mta_installs`): the page starts it and polls; closing
  the page changes nothing. One active job per server. At startup, jobs that were `QUEUED` or
  `RUNNING` become `INTERRUPTED` (the backend restarted); run the install again.
- **Steps, each a root script safe to repeat** (`bash -s`, through `sudo -n` for a non-root
  user): check the OS, packages (`apt-get` never prompts; waits for the dpkg lock), host name =
  the server's HELO host, Postfix settings (`postconf -e`), DKIM key, OpenDKIM config, start
  services, [webmail], read back the DKIM public key, hand it to DNS. Progress is
  `stepsDone / stepsTotal` exactly as finished; no estimate.
- **The user picks the OS** (`os`: ubuntu-22.04, ubuntu-24.04, almalinux-8, almalinux-9 (default),
  almalinux-10; `GET /api/v1/mta/os-choices`), as in the old app. The start is refused when the
  OS read at Connect differs, and the first step checks `/etc/os-release` on the server: a
  mismatch stops with "OS mismatch: server runs X, you picked Y" before anything changes.
  Packages per OS like the old script (AlmaLinux 8 enables powertools, 9 and 10 crb). MasterDB
  never installs the OS itself.
- **DKIM key made by MasterDB** (`mta/DkimKeyService`, V22 `mta_dkim_keys`): 2048-bit RSA, the
  private key a PKCS#8 PEM encrypted with `ENCRYPTION_KEY` (context `dkim:<server>:<domain>`),
  written to the server inside the install script on stdin (never a command line), never
  returned, logged or in the install log (the scrubber also hides its exact lines). A later
  step checks with openssl that the server's key is the saved one. A re-install reuses the key
  unless `newDkimKey` is set (or the domain changed).
- **DNS is never written silently**: the public key becomes the domain's DKIM setting
  (activity `DNS_SETTINGS_CHANGED`), the domain's A/MX/SPF already use the linked server's IP,
  and writing goes through the DNS module's preview → confirm → snapshot → write.
- **Log**: each output line goes through `mta/LogScrubber` (the mailbox password, any PEM
  private-key block, `password=`/`token=`/`api_key=`-style values) before it is stored; the
  newest 256 KB are kept. The mailbox password is sent once, inside the script on stdin, and
  is never stored.

| Call | Permission |
| --- | --- |
| `GET /api/v1/mta/candidates` → servers with `ready` / `reason` and their last install | MTA:VIEW |
| `GET /api/v1/mta/os-choices` | MTA:VIEW |
| `POST /api/v1/mta/installs` `{serverId, os?, newDkimKey?, webmail?, webmailLogin?, webmailPassword?}` → 202 job | MTA:CREATE (MTA:EDIT too if the server already has an MTA) |
| `GET /api/v1/mta/installs/{id}?logFrom=n` → status, steps, `stepsDone/stepsTotal`, log from `n`, `logLength`, DKIM public key | MTA:VIEW |
| `GET /api/v1/mta/installs?serverId=` → the server's last 20 installs | MTA:VIEW |

Errors: 409 `MTA_INSTALL_RUNNING`, 409 `SERVER_NOT_READY` (not connected, no root/sudo, no
linked domain, unsupported OS). A server can't be deleted while an install runs. Activity:
`MTA_INSTALL_STARTED`, `MTA_INSTALL_FINISHED`.

**MTA list and manager (job 5, V16).** Ported from the old app's `MtaControl`: start, stop,
restart and reset (`systemctl reset-failed`) of postfix, dovecot, opendkim or all three; plus
recent logs and the mail queue. Fixed scripts with checked arguments, run as root over SSH,
only on a server with an MTA installed by MasterDB and never while an install runs. The
status (states from `systemctl is-active`, versions, queue size) is read over SSH on
request and kept with the time it was read; nothing is guessed in between.

| Call | Permission |
| --- | --- |
| `GET /api/v1/mta/servers` / `GET …/{id}` (last status read, `checkedAt`, `message` if the read failed) | MTA:VIEW |
| `POST …/{id}/status` (read it now) | MTA:VIEW |
| `POST …/{id}/services/{postfix\|dovecot\|opendkim\|all}/{start\|stop\|restart\|reset}` → new status | MTA:RUN |
| `GET …/{id}/logs?source=postfix\|dovecot\|opendkim\|mail&lines=10..500` (journalctl, scrubbed) | MTA:VIEW |
| `GET …/{id}/queue` (`postqueue -j`: count + first 100) | MTA:VIEW |
| `POST …/{id}/queue/flush` (`postqueue -f`) | MTA:RUN |
| `DELETE …/{id}` (forget the MTA in MasterDB; nothing changes on the server) | MTA:DELETE |

Activity: `MTA_SERVICE_ACTION` (service, action, ok), `MTA_QUEUE_FLUSHED`, `MTA_REMOVED`.

#### Validation

Jobs, their results and exports, list status and single checks belong to the current
**workspace** (see "Workspaces"); servers and pacing are shared.

`validation/` (V17 on). Checks an address over SMTP **through a server**: MasterDB opens an SSH
connection to the server and asks it (SSH "direct-tcpip", nothing runs on the server) to connect to
the mail server's port 25, so the check leaves from the server's IP. The conversation uses the
server's probe identity: `EHLO <heloHost>`, `MAIL FROM:<mailFrom>`, `RCPT TO:<address>`, then
two made-up addresses at the same domain (catch-all test, remembered 15 min per mail server and
domain), then `QUIT`. No message is ever sent (never `DATA`).

**The 6 categories** (`validation/Category`): VALID, BOUNCE (no such mailbox, or a null MX),
SOFT_BOUNCE (mailbox full), REJECT (policy refusal), CATCH_ALL, UNKNOWN (not proven; never a
bounce). The rules (`engine/SmtpRules`, a test per reply in `SmtpRulesTest`) are the old app's,
plus: Gmail `5.2.1 ... disabled` = bounce; Microsoft `550 5.5.0 ... (S2017062302)` on the address
= bounce; a clear answer from the first mail server is final (only an unreachable server or a
temporary answer moves on to the next, up to 5). Refusals before RCPT (greeting, sender) are never
a bounce.

**Pacing** (`Pacing`, tables `validation_providers` and `validation_cooldowns`): per provider
(Google, Microsoft, Yahoo/AOL, every other mail server on its own) a wait between two checks of
one server, a wait across all servers, and 1.5 s between two checks of one server. A "slow down"
answer (421, 4.7.x, greylisting, ...) pauses that provider for that server 2 min, a "blocked"
answer 30 min, doubling each time up to 1 hour; the pause is in the database (survives a
restart). A check during a pause is not made: it is UNKNOWN with the time it ends.

**Yahoo / AOL are not checked** (decided 2026-11-10): they accept every address, so checking only wastes
server time and hurts the server's standing with Yahoo. When the first mail server is in the YAHOO group
(`.yahoodns.net`, `.yahoo.com`, the same match as the pacing), no SMTP connection is made and the result is
CATCH_ALL with the reason `not checked (Yahoo/AOL)`, in single checks and bulk jobs alike. Such addresses take
no pacing slot, cooldown or server turn (an old YAHOO pause is ignored), count once in the totals, and
"Retry unknown" never touches them. The YAHOO pacing row stays in the database, unused.

| Call | Permission |
| --- | --- |
| `GET /api/v1/validation/servers` → every server with `ready` / `reason` (connected + linked domain) | VALIDATION:VIEW |
| `POST /api/v1/validation/checks` `{email, serverId}` → category, reason, the provider's reply, MX, SMTP transcript | VALIDATION:RUN |
| `GET /api/v1/validation/checks` (`q`, `category`, sort createdAt/email/category/serverName) / `GET …/{id}` | VALIDATION:VIEW |

**Pacing settings**: `GET /api/v1/validation/pacing` (VALIDATION:VIEW) lists each provider's numbers and
every pause running now (server, provider, until, the answer that caused it); `PUT …/pacing/{GOOGLE|MICROSOFT|YAHOO|OTHER}`
`{gapMs, globalGapMs, rateCooldownS, blockCooldownS, maxCooldownS}` changes them (SETTINGS:EDIT, activity
`VALIDATION_PACING_CHANGED`).

**Bulk jobs (job 2, `validation/bulk/`, V18).** A job checks a pasted set of addresses (one per line; a CSV
row's first field with an `@`; duplicates and malformed lines are dropped and counted; at most 50,000) through
1 to 10 servers, in the background (`BulkRunner`): one worker per server, each with its own SSH connection,
taking the next address still to check (`for update skip locked`), so the work rotates between the servers.
A provider paused for one server is skipped by that server and taken by the others; with nothing else to do
a worker waits and says why. A "slow down" answer puts the address back (up to 3 tries) instead of saving it
as unknown. Each result is saved with the job's counters in one transaction; `pending` + the six categories
always equal `total` (check constraint). Stop keeps the results; Resume goes on with the rest; **Retry
unknown** moves the unknown addresses back to pending **in the same job** (never counted twice). A backend
restart frees the claims of the old workers and resumes every RUNNING job. A server that can't be reached
3 times in a row drops out; with no server left the job is STOPPED with the reason.

| Call | Permission |
| --- | --- |
| `POST /api/v1/validation/jobs` `{name?, emails, serverIds}` → 201 | VALIDATION:RUN |
| `POST /api/v1/validation/jobs` `{name?, listId, part?, serverIds}` → 201 (a list or one part, no size limit) | VALIDATION:RUN + LISTS:RUN |
| `GET /api/v1/validation/jobs?status=&q=` (`q`: job name, list name or job id, any case) / `GET …/{id}` (counters, servers with checked / state / message, checks per minute) | VALIDATION:VIEW |
| `POST …/{id}/stop`, `…/resume` `{serverIds?}`, `…/retry-unknown` `{serverIds?}` | VALIDATION:RUN |
| `DELETE …/{id}` (not while running) | VALIDATION:DELETE |
| `POST …/jobs/delete` `{ids}` (at most 100): deletes the finished / stopped ones with their results and exports; running or preparing ones are skipped and listed in `skipped` with the reason, unknown ids in `notFound`; each deleted job is logged | VALIDATION:DELETE |

Activity: `VALIDATION_JOB_STARTED`, `_STOPPED`, `_RESUMED`, `_RETRIED`, `_FINISHED`, `_DELETED`.

**Results, exports, List status (job 3, `ResultsController`).**

| Call | Permission |
| --- | --- |
| `GET /api/v1/validation/jobs/{id}/emails?category=VALID…UNKNOWN\|PENDING&q=` (list order, with reason, reply, server) | VALIDATION:VIEW |
| `GET …/jobs/{id}/export?category=VALID…UNKNOWN` → `.txt`, one address per line (`&format=csv`: the CSV below, one category); `category=DETAILS` → CSV (email, category, smtp_code, mail_server, server, checked_at, reason, provider_reply; UTF-8 BOM; cells starting with `= + - @` prefixed with `'`). For a job on a list the CSVs start with **the list's own columns** (its header) instead of `email`. Streamed; activity `VALIDATION_EXPORTED` | VALIDATION:EXPORT |
| `GET /api/v1/validation/status` → `{addresses, jobs, categories: {VALID: n, …}}`: every address validated in any job, counted once by its **latest** result | VALIDATION:VIEW |
| `GET /api/v1/validation/status/emails?category=&q=` (latest result per address, newest first) | VALIDATION:VIEW |

Single checks are kept 90 days (`app.validation.check-retention`, pruned daily 03:50 UTC).
Errors: 400 for a malformed address, 409 `SERVER_NOT_READY`, 424 `SSH_FAILED`. Tests use
`testsupport/FakeSmtpServer` (127.0.0.1) reached through the fake SSH server: no test talks to a
real mail server.

#### List management

`lists/` (V19 on). A **list** is one uploaded file with the old app's fields: name, ESP, country,
vertical, remove duplicates (yes/no) and split by N. Each list belongs to one **workspace**
(the one the user worked in when adding it; see "Workspaces"). **Since V34 a list is only for
bounce checks** ("Upload list to check"): it adds no contacts, links no brand, checks no consent
and holds no row. Bounces its validation finds still go on Do Not Email for every brand (see "Do
Not Email"). Contacts come from **Contacts → Import** (see "Contacts import"), which shares this
upload pipeline (`lists.kind` = `IMPORT`; every list call and query only sees `kind` = `CHECK`).
Tables:

| Table | What |
| --- | --- |
| `lists` | the details, the source (FILE from the PC, DRIVE from a Google Drive link), status, upload and import progress, the import report, the column mapping, the latest validation counts |
| `contacts` | one row per address MasterDB holds, **normalised** (trimmed, lowercased, domain in ASCII). Lists never add or delete contacts |
| `list_members` | one address of a list in file order (`seq` 1..records), its part, its contact **when the address is one** (NULL otherwise; filled in when it becomes a contact later, by hand or by an import), the address as written and the file row's **own columns** (jsonb array, in the order of `lists.columns`) so exports can give them back |
| `list_parts` | "split by N": parts of N members (a list that is not split has one part); each part can be validated on its own |
| `list_import_rows` | UNLOGGED staging for an import (see below) |

Indexes for 1M+ members: `(list_id, seq)` unique (a page of addresses is read by its numbers, never
with a big OFFSET), `(list_id, part_no, seq)`, `(contact_id, list_id)`, `lower(email)` (V34: "in other
lists", the validation copy's repeats, members joining their contact); `contacts.email` unique.

| Call | Permission |
| --- | --- |
| `GET /api/v1/lists` (`q` name, `esp`, `country`, `vertical`, `source`, `status`; sort name, records, esp, country, vertical, parts, createdAt, status, source) / `GET …/facets` | LISTS:VIEW |
| `GET /api/v1/lists/{id}` → `{list, parts}` (report, progress, mapping, validation) / `GET …/{id}/emails?part=&q=` | LISTS:VIEW |
| `PUT /api/v1/lists/{id}` `{name, esp, country, vertical}` (remove duplicates and split are fixed at import) | LISTS:EDIT |
| `DELETE /api/v1/lists/{id}` (409 while a validation job runs on it) | LISTS:DELETE |
| `GET /api/v1/lists/{id}/export?part=` → CSV with the file's own columns (UTF-8 BOM, `= + - @` defused), streamed | LISTS:EXPORT |

Activity: `LIST_CREATED`, `LIST_UPLOADED`, `LIST_IMPORT_STARTED`, `LIST_IMPORTED`, `LIST_IMPORT_FAILED`,
`LIST_UPDATED` (before → after), `LIST_DELETED`, `LIST_EXPORTED`.

**Upload list to check (job 2, `lists/imports/`; "Add list" before V34).** The browser never
sends a whole file in one request: the
website's proxy runs on Vercel, which caps a request body at about 4.5 MB.

1. `POST /api/v1/lists` with the details and either `source: FILE` + `fileName` (.txt or .csv; the
   old app took no .zip either) + `fileSize` (at most `APP_LISTS_MAX_FILE_SIZE`, 2 GB), or
   `source: DRIVE` + `driveUrl`. The list starts as UPLOADING (or DOWNLOADING).
2. `PUT /api/v1/lists/{id}/upload?offset=N` with the bytes (`application/octet-stream`, at most
   `app.lists.chunk-max` = 4 MB; the website sends 3 MB). The server writes from `received` on
   (a repeated chunk changes nothing, an overlapping one is written from where the file stands, one
   past `received` is 409 `UPLOAD_OFFSET_MISMATCH` with `received`), syncs to disk, then saves
   `received`: the progress bar shows only bytes the server has. `GET …/upload` says where to go on
   from after a break (same file chosen again).
3. With the whole file there the list is MAPPING: `GET …/preview` gives the first rows and the
   guess (separator `, ; TAB |` or none, header or not, the email column: a header named
   email/e-mail/courriel, else the column with the most addresses), `POST …/import`
   `{emailColumn, hasHeader}` queues it.
4. `ListImporter` (one import at a time, state in the DB): streams the file (UTF-8, BOM dropped,
   RFC 4180 quotes, a record over 1,000,000 characters stops it with the line number), checks each
   address with the validation syntax rules, and COPYs the valid rows into the UNLOGGED
   `list_import_rows`; then, 50,000 rows per transaction, adds the members in file order (each
   pointing to its contact when the address already is one), dropping repeats when "remove
   duplicates" is yes (case ignored, first one kept), numbering them and giving each its part. Progress: bytes read, then rows saved.
   After a restart an interrupted import starts again from the file (its members are cleared first).
   The file is deleted once the list is READY or FAILED.

**Import report** (on the list): `totalLines` (non-blank lines, header not counted), `imported`,
`invalid` (no valid address in the column), `duplicates` (repeats inside the file; removed or kept
as `duplicatesRemoved` says), `inOtherLists` (addresses of this list already in another list,
counted, never removed), `erased` (addresses skipped because they were erased: they never come
back). Lists have no brand any more (`brandId` is ignored; `PUT …/{id}/brand` is gone); old lists
keep their stored brand, unused.

**Google Drive** (`DriveLink`, `DriveDownloader`): the link must be https on drive.google.com or
docs.google.com (a file, `open?id=`, a Google Sheet → CSV export, a Google Doc → text export;
folders and slides are refused). The server then requests only HTTPS addresses on
drive.google.com, docs.google.com, drive.usercontent.google.com or *.googleusercontent.com, port
443: every redirect (at most 8) is checked before it is followed (SSRF guard). Google's "can't scan
this file for viruses" page is answered like its "Download anyway" button. A sign-in redirect, 401
or 403 = "not shared as Anyone with the link"; 404, quota (429) and too-big files (over the cap,
checked on the length and while streaming) end in FAILED with a sentence; a connection silent for
2 minutes is dropped. After a restart a download starts again. Tests use `FakeDriveServer`.

| Call | Permission |
| --- | --- |
| `POST /api/v1/lists` → 201 / `GET`, `PUT …/{id}/upload` / `GET …/{id}/preview` / `POST …/{id}/import` | LISTS:CREATE |

| Variable | Default |
| --- | --- |
| `APP_LISTS_UPLOAD_DIR` | `<tmp>/masterdb-uploads`; on the server `/var/lib/masterdb/uploads`, the Docker volume `list_uploads` |
| `APP_LISTS_MAX_FILE_SIZE` | `2GB` per list file |
| `APP_LISTS_MIN_FREE_DISK` | `2GB`: an upload that would leave less free disk is refused (409 `STORAGE_FULL`) |

Unfinished uploads expire after 48 h (column choices never made after 6 days): FAILED, file
deleted (hourly, `app.lists.cleanup-cron`).

**Bulk validation on lists (job 4, V20).** A job can start from an imported list or one of its
parts (`source` LIST, `list` = `{publicId, name, part}` in the job). Its addresses are never sent
through the website: the job starts as **PREPARING** and `BulkRunner.prepare` copies them from
`list_members` inside the database, 50,000 per statement, in list order, each address once (a
repeat kept in the list is checked at its first place and counted in `duplicates`); the job's
counters grow as it goes and `message` says how far ("Copying the list's addresses: 300,000 of
1,000,000."). Then it runs like any job (rotation, pacing, stop/resume, retry unknown); workers
take one address at a time from the database (`for update skip locked`), so a job of any size
never sits in memory. A restart copies a PREPARING job again. While a job is PREPARING or RUNNING
on a list, the list can't be deleted (409) and shows the job (`validation.running`, per part too).
When a job on a list stops or finishes, the list's **latest results** are recounted in the
background: the newest answer per address over every job of the list (`validation.counts`).
Pasting stays for quick tests (at most 50,000). Each job address keeps its list member
(`member_id`), so exports can give back the list's own columns; a page of a job's addresses with
no filter is read by number (fast on a million).

#### Brands (module 2)

`brands/` (V25). Each workspace (business) has its brands; a brand belongs to exactly one
workspace and never moves. Stored: `name` (once per workspace, case ignored), `domain` and
`sendingDomain` (optional, lowercase, each used by **one brand at most across every workspace**),
`timeZone` (IANA, default America/Toronto) and `language` (`en`/`fr`). Brands are **archived,
never deleted** (contacts, lists and later consent/unsubscribes point at them): an archived brand
keeps its links but can't be picked for a new list or contact (409 `BRAND_ARCHIVED`). A workspace
with brands can't be deleted. New permission module **BRANDS** (VIEW, CREATE, EDIT), granted by
the Owner per Admin like the others; nobody gets it by default.

| Call | Permission |
| --- | --- |
| `GET /api/v1/brands?archived=` → `[{publicId, name, domain, sendingDomain, timeZone, language, archived, archivedAt, contacts, lists, createdAt}]` (active first; archived only with `archived=true`) / `GET …/{id}` | BRANDS:VIEW |
| `GET /api/v1/brands/options` → `[{publicId, name, archived}]` for the brand pickers | any user in the workspace |
| `POST /api/v1/brands` `{name, domain?, sendingDomain?, timeZone?, language?}` → 201 | BRANDS:CREATE |
| `PUT /api/v1/brands/{id}` (the whole brand; blank domain clears it) / `POST …/{id}/archive` / `POST …/{id}/restore` | BRANDS:EDIT |

Activity: `BRAND_CREATED`, `BRAND_UPDATED` (before → after), `BRAND_ARCHIVED`, `BRAND_RESTORED`.

#### Contacts (module 3)

`contacts/` (V26). **One shared record per address** across every workspace (`contacts`, since
V19: trimmed, lowercased; now also `publicId`, `firstName`, `lastName`, `phone`). Per brand,
`contact_brands` says which brands a contact belongs to and its **first source** for that brand
(`CONTACT_IMPORT` + the row's source or the file's name and the import's id, `MANUAL` "Added by
hand", or `LIST_IMPORT` + a list's name for links made by lists before V34, and when): written once,
never overwritten. The **Contacts page of a workspace shows only contacts linked to one of its
brands**; a contact of another business is 404 there.

**Timeline** (`contact_events`, newest first): `CREATED`, `ADDED_TO_LIST`, `BRAND_LINKED`,
`EDITED`, `MERGED`, `VALIDATED`. Entries about the shared record (created, edited, merged) have no
workspace and show everywhere (`shared: true`); the others show only in their workspace (so one
business never sees another's lists or brands).

**What writes it:**
- **Contacts → Import** (`ContactImportWriter`, set-based inside each 50,000-row chunk): new
  addresses become contacts (+ `CREATED` via `CONTACT_IMPORT`), existing ones get their empty
  fields filled or overwritten (+ `EDITED` "before → after"), each row's contact is linked to the
  row's brand (+ `BRAND_LINKED`), consent given in the file is recorded (+ `CONSENT_GIVEN`). See
  "Contacts import". Lists add nothing since V34 (`ADDED_TO_LIST` entries are history).
- **Validation:** when a job completes, each checked address that is a contact gets `VALIDATED`
  with its category in the job's workspace (background; a retried job replaces its entries).
  The contact page shows the latest one.
- **Contacts page:** add by hand (an existing address is reused, only its **empty fields are
  filled**), edit name/phone, link to another brand, merge, erase.

**Merge** (`POST …/{id}/merge {contactId}`): the other contact is folded into this one: brand
links (when both have the same brand, the **earlier first source wins**), list rows and the whole
timeline move, empty fields are filled, the other record is deleted; a `MERGED` entry and
`CONTACTS_MERGED` in the activity log. A merged-away address imported again later becomes a new
contact (no alias table yet).

**Erase** (Owner only, right to be forgotten, `POST …/{id}/erase {email}` repeating the address):
the record, its brand links and timeline and its list rows go (lists' and parts' counts follow);
validation results and single checks keep their counts but the address becomes
`erased-<id>@erased.invalid` and the server replies/transcripts are cleared; activity-log entries
about the contact (and contacts merged into it) lose the address (`Erased contact`). Only the
**SHA-256 of the lowercased address** is kept (`erased_emails`), so it is skipped by every later
import (`erased` in the import report) and refused by hand (409 `CONTACT_ERASED`). Logged
`CONTACT_ERASED` with the first 12 characters of the hash, never the address.

| Call | Permission |
| --- | --- |
| `GET /api/v1/contacts` (`q` address or name, `brand`, `source` CONTACT_IMPORT\|LIST_IMPORT\|MANUAL, `domain`; sort email, domain, name, createdAt, firstSeenAt) → `{publicId, email, domain, firstName, lastName, brands:[{publicId,name}], firstSeenAt, createdAt}` | CONTACTS:VIEW |
| `GET /api/v1/contacts/{id}` → with `brands` (+ first source), `lists` here, latest `validation` here / `GET …/{id}/timeline` (paged) | CONTACTS:VIEW |
| `POST /api/v1/contacts` `{email, brandId, firstName?, lastName?, phone?}` → 201 `{created:true, contact}`, or 200 `{created:false, …}` for an existing address | CONTACTS:CREATE |
| `PUT /api/v1/contacts/{id}` `{firstName, lastName, phone}` / `POST …/{id}/brands` `{brandId}` | CONTACTS:EDIT |
| `POST /api/v1/contacts/{id}/merge` `{contactId}` | CONTACTS:DELETE |
| `POST /api/v1/contacts/{id}/erase` `{email}` → 204 | Owner |

Activity: `CONTACT_CREATED`, `CONTACT_UPDATED` (field names only, never values),
`CONTACT_BRAND_LINKED`, `CONTACTS_MERGED`, `CONTACT_ERASED`.

Each row of `GET /contacts` and the detail also carry `blocks` (active Do Not Email blocks seen
in this workspace: `{publicId, scope, reason, brand?, createdAt}`, global first); the list takes
`blocked=ANY|GLOBAL|BUSINESS|NONE`. Consent and blocks: see the next two sections.

#### Consent (module 4)

`consent/` (V27). **Wordings** are the exact words shown on a form, per brand, numbered 1, 2, 3 …
per brand: a new version is a new row, and a database trigger refuses any `UPDATE`/`DELETE` of
`consent_wordings`. Type `EXPRESS` (no end) or `IMPLIED` (ends `impliedMonths` after the opt-in,
default 24). An **opt-in** (`consent_records`) ties a contact to a wording version (its brand is
the consent's brand) with its proof: `source` (free text, e.g. "Website form"), `optedInAt`
(default now, never in the future), and the `ip` and/or the `form`/page; `note` optional. The
trigger refuses any edit (only `contact_id` may change, for a merge) and any delete outside an
erasure (the erase transaction sets `masterdb.erasing = on`). Wordings are per brand: consent for
one brand (or business) never covers another.

**Status per brand:** `NONE` (no opt-in) → `VALID`; `EXPIRED` (implied, past `expiresAt`);
`WITHDRAWN` (an unsubscribe of that brand or its whole business, active or since removed, at or
after the latest opt-in; a new opt-in is needed). `emailable` = `VALID` and no active block for
that brand. A new opt-in after an unsubscribe does **not** lift the block: removing it is a
separate, reasoned step.

| Call | Permission |
| --- | --- |
| `GET /api/v1/consent/wordings?brand=` → `[{publicId, brand, version, title, text, consentType, impliedMonths, createdAt, createdBy, latest, optIns}]` | CONSENT:VIEW |
| `POST /api/v1/consent/wordings` `{brandId, title, text, consentType?, impliedMonths?}` → 201 | CONSENT:CREATE |
| `GET /api/v1/contacts/{id}/consent` → `{brands:[{brand, status, latest, withdrawnAt, blocked, emailable}], history:[…]}` | CONTACTS:VIEW |
| `POST /api/v1/contacts/{id}/consent` `{wordingId, source, ip?, form?, optedInAt?, note?}` → 201 | CONSENT:CREATE |

Timeline: `CONSENT_GIVEN` (at the opt-in date). Activity: `CONSENT_WORDING_ADDED`, `CONSENT_RECORDED`.

#### Do Not Email (module 5)

`donotemail/` (V27). Blocks live in `suppressions`, **on the normalised address** (not the
contact id), so an address that is not a contact yet can be blocked and no import or merge can
bring it back:

| Scope | Reasons | Seen in |
| --- | --- | --- |
| `GLOBAL` | `HARD_BOUNCE`, `COMPLAINT`, `SPAM_TRAP`, `MANUAL` | every workspace |
| `WORKSPACE` (the whole business) | `UNSUBSCRIBE`, `MANUAL` | that workspace |
| `BRAND` | `UNSUBSCRIBE`, `MANUAL` | that brand's workspace |

One active block per address and scope (a second one answers 200 `created:false` with the
first). A block is **never deleted**: removing it needs a `note` and stamps `removed_*`; a
global block can only be removed by the **Owner**. An erasure deletes the address's rows (the
erased hash keeps it out for good) and an erased address can't be blocked (409 `CONTACT_ERASED`).
`source`: `MANUAL`, `VALIDATION`, and for later `FEED` (bounces/complaints from the sending
software) and `UNSUBSCRIBE_LINK`.

**Validation feeds the blocks** (`DoNotEmailService.fromValidationJob`, run when a bulk job
completes): our SMTP checker's hard-invalid result, category **`BOUNCE`** (the mailbox doesn't
exist, or the domain takes no mail), becomes a **global `HARD_BOUNCE`** block, source
`VALIDATION`, `ref_id` = the job, unless the address is already blocked globally. `SOFT_BOUNCE`,
`REJECT`, `CATCH_ALL`, `UNKNOWN` and `VALID` block nothing, and a later `VALID` never lifts a block.
Single checks (`/validation/check`) don't block: they are ad-hoc tests. A retried job adds nothing.

**Lists respect blocks** (counted live, so a new block shows at once): the list's `report` has
`blocked` (members blocked globally or for the whole business: lists have no brand) and `usable`
(= imported − blocked); each row of `GET /lists/{id}/emails` has `blocked` (the reason) when
blocked; `GET /lists/{id}/export?excludeBlocked=true` leaves them out. A list keeps every row (it
is a bounce check); a contacts import holds blocked rows and never imports them.

| Call | Permission |
| --- | --- |
| `GET /api/v1/do-not-email` (`q`, `scope`, `reason`, `brand`, `status` ACTIVE\|REMOVED\|ALL; sort email, createdAt, reason, scope, removedAt) → global blocks + this workspace's: `{publicId, email, scope, brand, reason, source, note, createdAt, createdBy, active, removedAt, removedBy, removedNote, contactId}` | DO_NOT_EMAIL:VIEW |
| `GET /api/v1/do-not-email/export` (same filters) → CSV, logged `DNE_EXPORTED` | DO_NOT_EMAIL:EXPORT |
| `POST /api/v1/do-not-email` `{email, scope, brandId?, reason, note}` → 201 `{created, block}` | DO_NOT_EMAIL:CREATE |
| `POST /api/v1/do-not-email/{id}/remove` `{note}` → the block, marked removed; global: Owner only | DO_NOT_EMAIL:DELETE |

Timeline: `BLOCKED`, `UNBLOCKED` (global ones are shared entries, shown in every workspace).
Activity: `DNE_BLOCKED`, `DNE_UNBLOCKED`, `DNE_VALIDATION_BLOCKS`, `DNE_EXPORTED`.

**Hooks for later modules:** `DoNotEmailService.add(...)` stores a block from a feed (bounces,
complaints, unsubscribe links); `Blocks.appliesTo / blocked(...)` give the SQL condition
"blocked for this brand" for segments, the audience builder and contacts imports
(`appliesToBrandExpr`: the brand of each row), which apply the consent rule above.

#### Contacts import (V28 checks, V34 Contacts → Import)

`contacts/imports/`. **Contacts are added only here** (and one by one on the Contacts page). An
import is a `lists` row with `kind` = `IMPORT`: it reuses the lists' upload (chunks or Drive link,
`ListUploadService`), the column guess, the background reader (`ListImporter`), the staging table
and `list_held_rows`; `ContactImportService` adds the mapping, the review and the views, and
`ContactImportWriter` writes the contacts. Steps (statuses):

1. **Upload** (UPLOADING / DOWNLOADING → MAPPING), as for lists; the import is named after the file.
2. **Map columns** (`POST …/{id}/map`): each column → `EMAIL` (required), `FIRST_NAME`, `LAST_NAME`,
   `PHONE`, `BRAND` (a brand's name, case ignored), `SOURCE`, `CONSENT` (yes/no: yes, y, true, 1,
   x, opt-in, …), `CONSENT_DATE` (ISO date or date-time, or yyyy/mm/dd; day-first dates are not
   guessed), `CONSENT_PROOF`; a column not listed is not imported. Defaults fill empty cells:
   `defaultBrandId` (needed without a brand column: every contact belongs to a brand), `defaultSource`,
   `defaultProof`. `existing`: `FILL_EMPTY` (default: an existing contact's empty fields are
   filled) or `OVERWRITE` (the file's non-empty values replace them; each change is an `EDITED`
   timeline entry "before → after", so nothing is lost). The preview's `guess` maps columns by
   their header names. Stored in `lists.import_options`.
3. **Check** (QUEUED → IMPORTING, phases READING, CHECKING → **REVIEW**, always: nothing is saved
   before "Import"). Set-based (`ListImporter.checkImport`):

| Row | What happens |
| --- | --- |
| no valid address, or the same address again in the file (the first row wins) | dropped, counted (`invalid`, `duplicates`) |
| brand cell names no active brand of this business, or no brand at all | dropped, counted (`unknownBrand`) |
| erased address (right to be forgotten) | never imported, never stored: only counted (`erased`) |
| on Do Not Email for the row's brand (global, business, or that brand) | **held** `BLOCKED`: **locked**, never imported |
| the brand has `consentRequired` and the row has no valid consent (not given in the file with a proof and a wording to record it on, and none valid on record: `ConsentSql.valid`) | **held** `NO_CONSENT`: import anyway (without consent: it won't pass audiences for that brand) or drop, with a note |
| anything else | ready: a new contact or an update (`readyNew`, `readyUpdates`) |

4. **Import** (`POST …/{id}/commit`, QUEUED → IMPORTING phase SAVING → READY): the file is read and
   checked once more (a block added meanwhile is still held, and a row imported anyway that is
   blocked now is held again), then per chunk: updates, new contacts, brand links (first source =
   the row's source or the file's name), consent records for rows with consent yes + a proof + a
   wording (latest wording version of the brand; dated by the file or now; not twice for the same
   opt-in time; `CONSENT_GIVEN` on the timeline), and list members with these addresses join their
   contact. Result: `created`, `updated` (contacts that actually changed), `consents`. Rows still
   held stay held and can be decided later; one imported anyway then is written at once.

`POST …/{id}/remap` goes back from REVIEW to MAPPING (the check and its decisions are forgotten);
`DELETE …/{id}` cancels an import not written yet (409 once imported: contacts are never removed
this way). A review left alone expires after `app.lists.review-expiry` (14 days). Erasing a contact
deletes its held rows. **Same file twice:** the file's SHA-256 (`lists.file_sha256`) is refused
when another import of this workspace (not FAILED) had it ("This file was already imported into
this business as “…” (date). The same file can't be imported twice."). Lists may check the same
file as often as needed.

| Call | Permission |
| --- | --- |
| `GET /api/v1/contacts/imports` (newest first) / `GET …/{id}` → `{publicId, fileName, source, status, message, upload, progress, mapping {hasHeader, columns, fields, defaultBrand, defaultSource, defaultProof, existing}, review {totalLines, ready, readyNew, readyUpdates, invalid, duplicates, unknownBrand, dropped, erased, holds:[{reason, held, released, dropped}], reviewedAt, reviewedBy}, result {created, updated, consents, importedAt}, createdBy, createdAt}` | CONTACTS:IMPORT |
| `POST /api/v1/contacts/imports` `{source, fileName, fileSize}` or `{source: DRIVE, driveUrl}` → 201 / `GET`, `PUT …/{id}/upload?offset=` / `GET …/{id}/preview` (+ `guess`) | CONTACTS:IMPORT |
| `POST …/{id}/map` `{hasHeader?, columns: {FIELD: index}, defaultBrandId?, defaultSource?, defaultProof?, existing?}` / `POST …/{id}/remap` | CONTACTS:IMPORT |
| `GET …/{id}/held` (`reason`, `status`, `q`) → `{seq, email, firstName, lastName, brand, reason, detail, locked, status, heldAt, decidedAt, decidedBy, note}` (`detail`: "Bounced (list check, 2026-11-30)", "Opt-in is empty", …) | CONTACTS:IMPORT |
| `POST …/{id}/held/release` `{reason?: NO_CONSENT, seqs?, note}` (import anyway; 400 for `BLOCKED`) / `POST …/{id}/held/drop` `{reason?, seqs?, note}` → `{rows, imported}` (note required; ≤ 1,000 seqs) | CONTACTS:IMPORT |
| `POST …/{id}/commit` (409 unless REVIEW) / `DELETE …/{id}` → 204 | CONTACTS:IMPORT |

Activity: `CONTACT_IMPORT_CREATED`, `_UPLOADED`, `_STARTED`, `_CHECKED`, `_ROWS_RELEASED`,
`_ROWS_DROPPED`, `_COMMITTED`, `CONTACT_IMPORTED`, `CONTACT_IMPORT_FAILED`, `_CANCELLED` (counts and
file names, never addresses).

**V34 and the data that was there:** contacts made by lists before stay as they are (with their
`LIST_IMPORT` first source and `ADDED_TO_LIST` entries). Lists that were waiting in REVIEW were
queued again and finish as plain bounce-check lists (all their rows, no check; their undecided
held rows were deleted): to add those addresses as contacts, import the file under Contacts →
Import. Held rows of lists already READY stay in the table as history (no page shows them).
`IMPORT_REVIEW` grants became `CONTACTS:IMPORT`.

**Import speed:** after the first chunk of a big import the touched tables are analyzed (fresh
statistics keep the next chunks on their indexes). Locally (V28), a 200,000-row file against
100,000 blocks and 100,000 opt-ins: read + check 6 s, write 27 s.

#### Validation freshness (V29)

A validation result stays good for **6 months** (`app.validation.fresh-months`).
`contacts.validated_at` / `validation_category` hold the newest conclusive result of a completed
job (UNKNOWN keeps the one before; filled from existing jobs by V29). Contacts carry `freshness`
FRESH | STALE | NEVER (`GET /api/v1/contacts?freshness=` filters); a list's page carries
`list.freshness {fresh, stale, never}` (members, counted live; not on the lists table).

**Nightly re-check** (`RecheckService`, 01:30 UTC, `app.validation.recheck-cron`): OFF by default.
When on, stale addresses that are in a READY list (oldest first, not blocked for every brand, not
already in a running re-check) go into one normal bulk job per workspace (source `RECHECK`, actor
MasterDB) on every ready server: our own SMTP checker only, the normal pacing and pauses. At most
`dailyCap` addresses per UTC day over all workspaces. A completed re-check job updates freshness
and blocks its hard bounces globally like any bulk job.

| Call | Permission |
| --- | --- |
| `GET /api/v1/validation/recheck` → `{enabled, dailyCap, freshMonths, queuedToday, staleInLists, lastRunAt, lastQueued, lastMessage, updatedAt, updatedBy}` | VALIDATION:VIEW |
| `PUT /api/v1/validation/recheck` `{enabled?, dailyCap?}` (1 to 50,000) | SETTINGS:EDIT |

Activity: `VALIDATION_RECHECK_CHANGED`, `VALIDATION_RECHECK_STARTED`.

#### Tags (module 8, V30)

A workspace's own labels on its contacts. Only registered tags can be used (an unknown tag id is a
400). `contact_tags (tag_id, contact_id, workspace_id)`; tagging and untagging go on the contact's
timeline (`TAGGED` / `UNTAGGED`, details `tag` = the name then, `via` SINGLE | BULK). Contacts list
rows and the contact detail carry `tags` (this workspace's only); `GET /api/v1/contacts?tag=` filters.
A merge keeps the tags of both; erasure deletes them.

| Call | Permission |
| --- | --- |
| `GET /api/v1/tags` → `[{publicId, name, description, contacts, createdAt, updatedAt}]` | TAGS:VIEW |
| `GET /api/v1/tags/options` → `[{publicId, name}]` | anyone in the workspace |
| `POST /api/v1/tags` `{name, description?}` → 201; 409 for a name already used | TAGS:CREATE |
| `PUT /api/v1/tags/{id}` `{name, description?}` (rename; contacts keep it) | TAGS:EDIT |
| `DELETE /api/v1/tags/{id}` → 204 (off every contact); 409 `TAG_IN_USE` while a live segment's current version uses it | TAGS:DELETE |
| `POST /api/v1/contacts/{id}/tags` `{tagId}` / `DELETE /api/v1/contacts/{id}/tags/{tagId}` → the contact's tags | TAGS:EDIT |
| `POST /api/v1/contacts/tags/bulk` `{tagId, action: ADD\|REMOVE, contactIds?: [≤1000] \| filter?: {q, brand, source, domain, blocked, freshness, tag}}` → `{tag, action, changed}` | TAGS:EDIT |

Bulk = one statement (`insert … select` + one timeline row per contact that changed, in the same
statement); a change of 10,000+ rows runs `ANALYZE contact_tags`. Activity: `TAG_CREATED`,
`TAG_RENAMED`, `TAG_DELETED`, `CONTACTS_TAGGED`, `CONTACTS_UNTAGGED` (counts, no addresses for bulk).

#### Segments (module 9, V31)

Saved filters on the workspace's contacts. `segments` (name, current version; "delete" archives)
+ `segment_versions` (the filter as JSON, never updated: trigger). Saving a changed filter adds the
next version; the same filter again adds none. `matched` = count when saved.

Definition (all optional; AND between fields, OR inside one): `brands`, `tags`, `withoutTags`,
`lists` (public ids), `firstSource` LIST_IMPORT | MANUAL, `domains`, `freshness` FRESH | STALE |
NEVER, `validation` VALID | CATCH_ALL | BOUNCE | SOFT_BOUNCE | REJECT | NONE, `consent` VALID |
NOT_VALID and `doNotEmail` BLOCKED | NOT_BLOCKED (both judged for `brands`, or every brand of the
workspace). Always only contacts linked to a brand of the workspace. Unknown ids are a 400 when
saving; in an old version a deleted tag or list matches nobody ("has") or is ignored ("hasn't").

| Call | Permission |
| --- | --- |
| `GET /api/v1/segments` → `[{publicId, name, description, version, matched, updatedAt}]` | SEGMENTS:VIEW |
| `GET /api/v1/segments/options` → `[{publicId, name, version}]` | anyone in the workspace |
| `POST /api/v1/segments/preview` `{definition}` → `{count, sample: [5 masked a***@domain]}` (live, not saved) | SEGMENTS:VIEW |
| `GET /api/v1/segments/{id}` → current `definition`, `names` (id → name, null = deleted), `versions[]` | SEGMENTS:VIEW |
| `GET /api/v1/segments/{id}/count` · `GET /api/v1/segments/{id}/versions/{n}` | SEGMENTS:VIEW |
| `POST /api/v1/segments` `{name, description?, definition}` → 201 (v1) · `PUT /api/v1/segments/{id}` (new version if the filter changed) | SEGMENTS:CREATE / EDIT |
| `DELETE /api/v1/segments/{id}` → 204 (archived; exports keep naming its versions) | SEGMENTS:DELETE |

Activity: `SEGMENT_CREATED`, `SEGMENT_UPDATED` (version, matched), `SEGMENT_ARCHIVED`.

#### Sending rules (module 10, V32)

Who may be in an audience. One rule set per business (`brand_id` NULL) and optionally per brand;
every change is a new row (`version` 1, 2, …; never updated: trigger). In force for a brand: its
newest row unless `inherit`, else the business's newest, else the defaults (consent where required,
fresh 6 months, no conclusive result out, catch-all in, no cap).

Always applied, not stored, nobody can turn them off: erased, Do Not Email (global, business,
brand), an invalid last result (BOUNCE, SOFT_BOUNCE, REJECT), valid consent for a brand marked
`consentRequired`. Adjustable: `requireConsent` (every brand), `requireFresh` + `freshMonths`
(1–24), `excludeUnknown` (no conclusive result), `excludeCatchAll`, `maxEmailsPerWeek` (1–50,
**stored only** for the future sending software; nothing sends).

| Call | Permission |
| --- | --- |
| `GET /api/v1/sending-rules` → `{business?, businessEffective, brands: [{brand, own?, effective: {from: BRAND\|BUSINESS\|DEFAULT, rules}}], always}` | SENDING_RULES:VIEW |
| `GET /api/v1/sending-rules/history?brand=` → versions newest first | SENDING_RULES:VIEW |
| `PUT /api/v1/sending-rules` `{brandId?, inherit?, requireConsent?, requireFresh?, freshMonths?, excludeUnknown?, excludeCatchAll?, maxEmailsPerWeek? (0 = none), note?}` (omitted = value in force) → overview | SENDING_RULES:EDIT (Owner always; grantable) |

Activity: `SENDING_RULES_CHANGED` (brand, version, before, after, note).

#### Audience builder (module 11, V33)

A brand + segments to include (any of) and exclude (none of) → the rules in force applied in a
fixed order, each removing from what is left: `ERASED`, `BLOCKED`, `INVALID`, `NO_CONSENT`,
`NOT_FRESH`, `UNKNOWN`, `CATCH_ALL`. **No sending, no connection to Acelle or any outside
service**: the result is a CSV. The request has no switch to skip a rule.

| Call | Permission |
| --- | --- |
| `POST /api/v1/audiences/preview` `{brandId, include: [≥1], exclude: []}` → `{brand, include, exclude (with versions), matched, steps: [{rule, label, applied, removed, remaining}], eligible, rules, brandConsentRequired}` | AUDIENCES:VIEW |
| `POST /api/v1/audiences/exports` (same body) → 201 export | AUDIENCES:EXPORT |
| `GET /api/v1/audiences/exports` (newest 100) · `GET /api/v1/audiences/exports/{id}` → `{…counts, rules, createdBy, expiresAt, available, downloads}` | AUDIENCES:VIEW |
| `GET /api/v1/audiences/exports/{id}/download` → `text/csv` `email,first_name,last_name` (BOM, cells defused); 410 `EXPORT_EXPIRED` after the download time | AUDIENCES:EXPORT |

An export keeps only contact ids (`audience_export_members`, cascade on erasure; moved on merge)
for **7 days** (`app.audiences.keep-days`); an hourly job (`app.audiences.purge-cron`) purges them
after, the record and counts stay. A download re-checks Do Not Email, so a block added since is
respected. Activity: `AUDIENCE_EXPORTED` (brand, segment versions, rules, counts; never an
address), `AUDIENCE_DOWNLOADED` (rows).

**Performance.** Counts, bulk tagging and exports are single set-based statements (EXISTS / IN
over indexed keys, the consent and block sets joined whole). They run with
`SET LOCAL enable_nestloop = off` (`SegmentSql.setBased`): right after a bulk insert the planner's
statistics are stale and it picked a loop per contact (audience preview 618 s on 100,000
contacts); with hash/merge joins only it stays linear whatever the statistics. Measured
(`AudienceScaleTest`, embedded PG on a PC, stale statistics, `-Daudience.scale=400000`): 400,000
contacts → audience preview 4.0 s, export 7.9 s, CSV download 1.5 s, bulk tag of 216,000 contacts
18 s; 100,000 → preview 0.9 s, export 1.5 s.

#### Dashboard (M2.4)

`GET /api/v1/dashboard/summary` (DASHBOARD:VIEW): counted from the database at the call,
only numbers that exist today:

```json
{"generatedAt":"…","users":{"total":5,"active":2,"invited":2,"disabled":1},
 "openSessions":2,"activity":{"last24Hours":7,"last7Days":8},
 "workspace":{"publicId":"…","name":"Loans","lists":3,"listAddresses":12000,"validationJobs":4,
              "runningJobs":1,"checkedLast7Days":5000,"singleChecksLast7Days":12}}
```

Users, sessions and activity are shared numbers; `workspace` counts the **current
workspace** only (left out when the sign-in has none).

Open sessions use the same rule as sign-in (not revoked, before the absolute end, seen within the
idle limit, account ACTIVE). **For the Owner only**, `lastBackup` `{at, ok, sizeBytes}` from the
server's backup state (see "Backups page"); left out until the server has written one.


**Module cards** (second half): `GET /api/v1/dashboard/overview[?refresh=true]` (DASHBOARD:VIEW,
403 `WORKSPACE_REQUIRED` without a current workspace). The current workspace only:

| Card | Numbers | Sent only with |
|---|---|---|
| `contacts` | total, new in 7 / 30 days (first link to this business), by brand, by first source type + top 5 sources | CONTACTS:VIEW |
| `health` | fresh / stale / never checked (`app.validation.fresh-months`), last result per category (catch-all share = `CATCH_ALL` / checked) | CONTACTS:VIEW |
| `doNotEmail` | active global blocks, this business's blocks (business + brand) and its unsubscribes, added in 7 days, newest 5 | DO_NOT_EMAIL:VIEW |
| `consent` | per active brand, its linked contacts by VALID / EXPIRED / WITHDRAWN / NONE (the ConsentService rule as joins) | CONSENT:VIEW |
| `imports` | newest 5 contacts imports, rows still HELD and the imports that have them, duplicate files refused (30 days / all); `canReview` always true (kept for the API) | CONTACTS:IMPORT |
| `validation` | running and newest 5 finished jobs, jobs in 7 days, nightly re-check (on/off, cap, last run, next run) | VALIDATION:VIEW |
| `audiences` | exports in 7 days and their addresses, newest 5 exports (no segment counts: those take seconds) | AUDIENCES:VIEW |
| `trend.weeks` | 12 Mondays (UTC): contacts linked by the end of each week; blocks that applied here then (a series is left out without its permission) | CONTACTS:VIEW / DO_NOT_EMAIL:VIEW |
| `allBusinesses` | distinct contacts over every business (a contact in two counts once), global blocks, per workspace contacts + business blocks | Owner |

No sending numbers (sent, opens, clicks, revenue): MasterDB doesn't send.

How it stays fast: every card is one set-based statement in one read-only transaction with
`SET LOCAL enable_nestloop = off` and `SET LOCAL work_mem = '64MB'` (both end with the transaction;
no global setting). The whole summary of a workspace is cached for `app.dashboard.cache-ttl`
(`APP_DASHBOARD_CACHE_TTL`, default 2 minutes) and cut per caller. Past the TTL the old copy is
sent at once and a background thread recounts; `refresh=true` recounts at once (at most every 5 s).
A count over 1 s is logged at INFO with the time per part. Benchmark (`DashboardScaleTest`,
`-Ddashboard.scale=400000`, embedded PG on a PC): 400,000 contacts → first count ~2.3 s
(stale or fresh statistics), cached 10–15 ms; 100,000 → 0.7–0.9 s.
#### Storage line

`storage/`. `GET /api/v1/storage` → `{usedBytes, totalBytes, databaseBytes, filesBytes, countedAt}` for the line at
the bottom of the second sidebar ("Storage: 3.2 GB of 80 GB"): the PostgreSQL database
(`pg_database_size`) plus stored files (uploads waiting to be imported in `APP_LISTS_UPLOAD_DIR`, and the
database backups listed in the backup status file), out of the size of the disk the uploads live on.
Counted at most every `app.storage.cache` (5 minutes). Any signed-in user, read-only; 204 when the numbers
can't be read (the website then hides the line).

#### Users, invitations, my account (M1.5)

| Call | Permission | What |
| --- | --- | --- |
| `GET /api/v1/users?q=&status=&page=&size=&sort=` | USERS:VIEW | search email/name, filter ACTIVE/INVITED/DISABLED, sort email, fullName, status, createdAt, lastLoginAt |
| `GET /api/v1/users/{id}` | USERS:VIEW | + effective permissions, recovery codes left, open sessions |
| `POST /api/v1/users/invites` `{email, fullName?, permissions[]}` | USERS:CREATE | 201; emails a link valid **72 h, once**; 409 if the email exists |
| `POST /api/v1/users/{id}/invite/resend` | USERS:CREATE | new link, the old one stops working |
| `DELETE /api/v1/users/{id}/invite` | USERS:DELETE | removes the never-used account |
| `POST /api/v1/users/{id}/disable` · `/enable` | USERS:EDIT | disable ends all their sessions |
| `POST /api/v1/users/{id}/2fa/reset` | USERS:EDIT | enrol again at next sign-in; sessions end |
| `PUT /api/v1/users/{id}/permissions` `{permissions[]}` | USERS:EDIT | replaces the grants |
| `GET /api/v1/users/{id}/sessions` · `DELETE .../sessions/{sid}` · `DELETE .../sessions` | USERS:VIEW / EDIT | list, end one, end all |
| `POST /api/v1/invites/check` `{token}` · `/accept` `{token, fullName, password}` | none (the token) | 410 `LINK_INVALID` for any unusable link; accept continues with `TWO_FACTOR_SETUP_REQUIRED` + `md_preauth` |
| `POST /api/v1/account/password` `{currentPassword, newPassword}` | signed in | 400 `CURRENT_PASSWORD_INCORRECT` (counts towards the lock); success ends every other session |
| `GET /api/v1/account/sessions` · `DELETE /api/v1/account/sessions/{sid}` · `POST /api/v1/account/sessions/revoke-others` · `POST /api/v1/account/logout-everywhere` | signed in | own sessions (`current` marks this one) |
| `GET /api/v1/account/2fa` · `POST /api/v1/account/2fa/recovery-codes` `{code}` | signed in | status; new codes after a current code |
| `GET /api/v1/account/preferences` · `PUT /api/v1/account/preferences` (full object, `version` 1) | signed in | the user's own look (Settings › General): theme, template, accent, customAccents (≤8), shape, font, textSize, density and 6 on/off switches. Per user, never workspace-wide; `'{}'` in `users.preferences` = defaults; a bad or unknown value → 400 `VALIDATION_FAILED`, one entry per field; `customAccents` left out keeps the saved list. Also in `/auth/me` as `preferences` |
| `GET /api/v1/account/sign-ins?from=YYYY-MM-DD&to=YYYY-MM-DD` | signed in | own sign-ins per day (America/Toronto, ≤366 days, default this year) from the activity log: `days[{date,ok,failed}]`, `totals`, `last{at,userAgent,ip}`, `joinedAt` |

Rules no permission lifts: **the Owner is never the target** of an admin action (403);
**nobody acts on their own account** through `/users` (409); **a non-owner can only grant or
remove permissions they hold** (403). Passwords: at least 12 characters, at most 72 bytes,
not the email (`auth/password/PasswordPolicy`). Email links carry the token after `#`
(`/accept-invite#...`, `/reset-password#...`), never in a query string; table
`account_tokens` (`V5__account_tokens.sql`) keeps only its SHA-256. Invitation, accept and
reset calls share a per-address rate limit (`link` bucket, 10/min, 50/h).

#### Forgot / reset password (M1.6)

| Call | Answer |
| --- | --- |
| `POST /api/v1/auth/password/forgot` `{email}` | **always** 202 with the same message, account or not. Only an ACTIVE account gets an email, at most one a minute; the email leaves after the request, off its thread (`app.mail.async`), so the timing does not tell either |
| `POST /api/v1/auth/password/reset/check` `{token}` | 200 `{expiresAt}` or 410 `LINK_INVALID` |
| `POST /api/v1/auth/password/reset` `{token, password}` | 204; the link (30 min, `app.auth.reset-ttl`) works once, the newest one only; **every session ends**, a lock is lifted. It does not sign in, and never skips 2FA |

#### Email (Resend)

`mail/`: `AccountMails` builds the invite and reset emails (clean HTML + text, no images,
no tracking, times in Toronto time); `MailConfig` picks the sender:

| Where | Sender | What happens |
| --- | --- | --- |
| production with `RESEND_API_KEY` | `ResendMailSender` | `POST https://api.resend.com/emails`; success = INFO `email sent: to=j***@... id=...`; failure = one ERROR line with status and Resend's error name, never the key, body, link or Resend's message |
| production without the key | `LogMailSender` (WARN) | app starts; WARN at startup and `email not sent (RESEND_API_KEY not set) ... link=https://.../accept-invite#AbCd…` per email |
| `local` profile | `LogMailSender` | nothing sent; the **full** link is logged so you can click it |
| tests | `LogMailSender` / a capturing test sender | nothing sent; link token masked |

Sending never throws: an invite is created even if its email fails, and can be resent.

#### Login failures

| Situation | Answer |
| --- | --- |
| Unknown email, wrong password, invited or disabled account | 401 `INVALID_CREDENTIALS`, **the same body for all**, never which one. Each costs one BCrypt comparison (against a dummy hash when there is no usable one), so the timing is about the same too |
| 5 wrong passwords in a row (`APP_AUTH_LOCKOUT_MAX_ATTEMPTS`) | 429 `ACCOUNT_LOCKED` with `Retry-After`, `retryAfterSeconds` and `lockedUntil`, for 15 minutes (`users.locked_until`). While locked the password is **not checked**, so the answer is the same whether it was right. A success resets the count; the end of a lock starts a fresh count. Made-up emails are locked the same way (in memory), so "locked" does not reveal which emails exist |
| More than 10 attempts a minute or 50 an hour from one address | 429 `RATE_LIMITED` with `Retry-After`, before the body is read |
| Empty or oversized fields | 400 `VALIDATION_FAILED` (values never echoed) |

429 rather than 423 for the lock: 423 is WebDAV's "resource locked for editing"; 429 with
`Retry-After` is what clients and proxies already understand as "come back later". The
code tells the two 429s apart.

#### Sessions

- **Opaque token, not a JWT.** The cookie holds 32 random bytes (256 bits, base64url).
  `user_sessions` (`V2__user_sessions.sql`) stores only their SHA-256, plus `public_id`,
  `user_id`, `created_at`, `last_seen_at`, `expires_at`, `revoked_at`, `ip` and
  `user_agent` (cut to 255). Every request looks the row up anyway, so a JWT would only
  add a signing key to guard and rotate. With the row as the single truth, revoking it,
  disabling the user or expiry takes effect on the very next request.
- **Lifetime:** idle 12 h (`last_seen_at`, written at most once a minute), absolute
  7 days (`expires_at`). A disabled user's sessions stop working at once.
- **Cookie** `md_session`: `HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=604800`, **no
  `Domain`**: the browser keeps it for exactly the host that set it, `db.nordencapital.ca`
  (through the website's proxy). `Secure` is off only in the `local` profile
  (`app.auth.cookie.secure`), because http://localhost:8080 is not HTTPS.
- The active-sessions page and "log out everywhere" (M1.5) only need to set `revoked_at`.

#### Client address

The login rate limit, `user_sessions.ip` and the audit lines need the visitor's address,
but every request arrives from Vercel. The website's proxy therefore sends `X-Client-IP`
(from Vercel's `x-real-ip`, which Vercel sets itself) and drops any `X-Client-IP` /
`X-Forwarded-For` the caller sent. `web/security/ClientIp` believes a well-formed
`X-Client-IP`; without one it uses the connection's address (Caddy overwrites an outside
`X-Forwarded-For`, and Tomcat accepts the header only from the local proxy). A raw
`X-Forwarded-For` is never read. **Known weakness while the proxy secret is removed:**
anyone calling the API directly can send any `X-Client-IP`, so the per-address login
limit can be dodged (the per-account lock still holds) and the session list shows
whatever address was sent.

#### CSRF

The cookie belongs to the website's domain and is `SameSite=Lax`, so browsers do not send
it on cross-site POSTs, and CORS refuses other sites' pages calling this server directly.
Spring Security's CSRF tokens are off. (The website's own same-site check on writes is
also removed for now, see masterdb-frontend.)

#### Audit log lines

INFO, with the masked email, the user and session public ids, the client address and the
request id; never a password, token or hash:

```
login succeeded: j***@nordencapital.ca user=<uuid> session=<uuid> ip=203.0.113.7 requestId=...
login failed (wrong password): j***@nordencapital.ca attempts=2 ip=... requestId=...
login failed (unknown account): n***@example.com ip=... requestId=...
login failed (wrong password), account locked: j***@... attempts=5 until=... ip=... requestId=...
login refused, account locked: j***@... until=... ip=... requestId=...
login rate limit reached: ip=... retryAfter=42s requestId=...
logout: j***@nordencapital.ca user=<uuid> session=<uuid> ip=... requestId=...
```

The reason in brackets is for the server log only; the API never says it.

#### Activity log (M1.8)

Table `activity_log` (`V6__activity_log.sql`): time, `action`, actor and target (public id +
email; a made-up email from a failed sign-in is stored **masked**), client address, user
agent, request id and small JSON `details` (never a password, token, code or hash). No
foreign keys: entries outlive the accounts. Written in the same transaction as the action
(`activity/ActivityLog`), so an action that fails leaves no entry.

Recorded: `LOGIN_SUCCEEDED`, `LOGIN_FAILED` (with a reason), `ACCOUNT_LOCKED`, `LOGOUT`,
`TWO_FACTOR_ENROLLED`, `TWO_FACTOR_RESET`, `RECOVERY_CODE_USED`, `RECOVERY_CODES_REGENERATED`,
`USER_INVITED`, `INVITE_RESENT`, `INVITE_CANCELLED`, `INVITE_ACCEPTED`, `USER_DISABLED`,
`USER_ENABLED`, `PERMISSIONS_CHANGED` (added / removed), `PASSWORD_CHANGED`,
`PASSWORD_RESET_REQUESTED`, `PASSWORD_RESET`, `SESSION_REVOKED`, `SESSIONS_REVOKED`,
`ACTIVITY_EXPORTED`, `WORKSPACE_SWITCHED`, `WORKSPACE_CREATED`, `WORKSPACE_RENAMED`,
`WORKSPACE_DELETED`, `USER_WORKSPACES_CHANGED` (and the DNS, server, validation and list
actions of those modules). Each entry also has the **workspace** it happened in
(`workspacePublicId`, `workspaceName`, from `V24`; empty outside a workspace).

**Owner only** (Administration): everyone else gets 403, whatever their grants. What
everyone does is still recorded. Backups add `BACKUP_REQUESTED`, `BACKUP_RESTORE_REFUSED` and
`BACKUP_REQUEST_FINISHED` (written by the helper on the server).

| Call | Who |
| --- | --- |
| `GET /api/v1/activity?action=&user=&q=&from=&to=&workspace=&page=&size=&sort=occurredAt,asc` | Owner (`workspace` = a workspace's public id) |
| `GET /api/v1/activity/export?...same filters` → `text/csv` (UTF-8 BOM, at most 100,000 rows, cells starting with `= + - @` are prefixed with `'`; last columns `workspace`, `workspace_id`) | Owner; the export is itself logged |

Retention: entries older than `app.activity.retention` (365 days) are deleted daily at
03:40 UTC (`ActivityQuery.prune`).

#### Filter order

RequestIdFilter → RequestLoggingFilter → CORS → LoginRateLimitFilter →
docs-off filter → Spring Security (session cookie, access rules) → controllers.

#### Try it locally

Without Docker (embedded PostgreSQL, empty at every start, `local` profile, port 8080):

```bash
./mvnw -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt -Dmdep.includeScope=test
java -cp "target/test-classes;target/classes;$(cat target/cp.txt)" ca.nordencapital.testsupport.LocalDevServer
```

(`;` separates the classpath on Windows, `:` elsewhere.) Set `BOOTSTRAP_OWNER_EMAIL` /
`_PASSWORD` in the environment first to get an Owner. Emails are not sent locally: the
invite / reset link is printed in full in the log. Then run the frontend with
`BACKEND_URL=http://localhost:8080`.

Or with Docker: `./mvnw spring-boot:run` (the `local` profile: cookie not `Secure`). Create
the first account with the `BOOTSTRAP_OWNER_*` variables, then sign in through the frontend
pointed at `http://localhost:8080`.

### API conventions

Every endpoint lives under `/api/v1`. These rules hold for every module; the code is in
`src/main/java/ca/nordencapital/masterdb/web/`.

#### Errors

Every error, from a controller, from Spring MVC, or from the container's `/error` forward,
is `application/problem+json` ([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)):

```json
{
  "title": "Bad Request",
  "status": 400,
  "detail": "The request has invalid fields.",
  "instance": "/api/v1/contacts",
  "code": "VALIDATION_FAILED",
  "errors": [
    { "field": "email", "message": "must be a well-formed email address" }
  ],
  "timestamp": "2026-11-06T17:03:34.933Z",
  "requestId": "3f2b9c1e-8a8d-4c7e-9a43-0f4b8d1c2e55"
}
```

- Clients switch on `code`; `title` and `detail` are for people and may change.
- `instance` is the path only, never the query string. Rejected values are never echoed back.
- `errors` (`field` + `message`) only appears with `VALIDATION_FAILED`.
- A 500 always says "An unexpected error occurred. Quote the requestId when reporting it."
  The exception and stack trace go to the server log with the same `requestId`, never to the client.

| `code` | Status | When |
| --- | --- | --- |
| `VALIDATION_FAILED` | 400 | Bean validation on a body or a parameter, wrong type (`?size=abc`), missing required parameter, bad `page`/`sort`, `BadRequestException.validation(...)` |
| `MALFORMED_JSON` | 400 | Body missing, not JSON, or the wrong JSON shape |
| `BAD_REQUEST` | 400 | `BadRequestException` and other client errors |
| `UNAUTHORIZED` / `FORBIDDEN` | 401 / 403 | Reserved for auth (M1); `FORBIDDEN` also for a refused CORS origin |
| `NOT_FOUND` | 404 | Unknown route, `NotFoundException` |
| `METHOD_NOT_ALLOWED` | 405 | Wrong HTTP method (the `Allow` header lists the right ones) |
| `NOT_ACCEPTABLE` | 406 | `Accept` the endpoint cannot produce |
| `CONFLICT` | 409 | `ConflictException` |
| `CONTENT_TOO_LARGE` | 413 | Upload or body over the limit |
| `UNSUPPORTED_MEDIA_TYPE` | 415 | Wrong `Content-Type` |
| `TOO_MANY_REQUESTS` | 429 | Reserved for rate limits |
| `SERVICE_UNAVAILABLE` | 503 | Reserved |
| `INTERNAL_ERROR` | 500 | Anything unexpected |

In code, throw `NotFoundException`, `ConflictException` or `BadRequestException`
(package `web.error`). Their message becomes `detail`, so write it for the user and keep
internals out of it. Anything else becomes a generic 500. Never build error bodies by hand.

#### Request ID

- The `X-Request-Id` request header is reused when it is 1 to 64 characters of
  `[A-Za-z0-9-]`; otherwise (missing or unsafe) the server generates a UUID.
- It comes back as the `X-Request-Id` response header on every response, appears as
  `requestId` in every error body, and is on every log line as `[<id>]`.

#### Request log

One line per request: `GET /api/v1/status 200 3ms requestId=...`. The path only: no query
string, headers or bodies, because emails travel in them. `/actuator/health` is not logged.

#### Pagination

List endpoints take `@ParameterObject PageParams` and return `PageResponse<T>`:

| Param | Default | Rules |
| --- | --- | --- |
| `page` | `0` | Zero-based; negative → 400 `VALIDATION_FAILED` |
| `size` | `25` | Clamped to 1..100 (never an error) |
| `sort` | per endpoint | `field` or `field,asc\|desc`, repeatable (`?sort=lastName&sort=createdAt,desc`). Only the fields the endpoint whitelists; anything else → 400 `VALIDATION_FAILED` |

```json
{ "items": [ ... ], "page": 0, "size": 25, "totalItems": 1234, "totalPages": 50 }
```

`size` is the page size used (after clamping), not the number of items on this page.

```java
private static final Set<String> SORTABLE = Set.of("createdAt", "email");

@GetMapping
PageResponse<ContactDto> list(@ParameterObject PageParams params) {
    Pageable pageable = params.toPageable(SORTABLE, Sort.by("createdAt").descending());
    return PageResponse.from(repository.findAll(pageable), ContactDto::from);
}
```

#### JSON

Dates are ISO-8601 strings in UTC (`2026-11-06T12:00:00Z`), never numeric timestamps; use
`Instant` in DTOs. Fields that are `null` are left out of the response.

### Backups

The database is backed up every night on the VPS, and every Sunday a restore of the
newest backup is tested automatically. The files are in `deploy/backup/`;
`deploy/vps-setup.sh` installs them on a new server.

| What | Where |
| --- | --- |
| Dumps | `/var/backups/masterdb/masterdb-YYYYmmdd-HHMMSS.dump` (scheduled), `...-manual.dump` ("Back up now"), `...-safety.dump` (made before a restore). Root only: folder 700, files 600 |
| Format | `pg_dump -Fc`: compressed, restored with `pg_restore` |
| When | Daily at 03:15 server time (Europe/Berlin), up to 10 min later at random. Missed runs (server off) catch up at boot. Changeable from the Backups page (daily / weekly, time) |
| Kept | 14 days (`RETENTION_DAYS` in `/etc/masterdb-backup/backup.env`, set from the Backups page, 1–365), but always the newest 3 whatever their age. Old ones are deleted only after a new dump has been written and checked, so a failing backup never deletes good ones |
| Restore test | Sundays at 04:00: restores the newest dump into a throwaway container and compares `flyway_schema_history` with the live DB. Prints `PASS` or `FAIL` |
| Scripts | `/usr/local/sbin/masterdb-backup`, `/usr/local/sbin/masterdb-restore-test`, `/usr/local/sbin/masterdb-backup-status` (writes `status.json`), `/usr/local/sbin/masterdb-backup-control` (Backups page helper) |
| Status | `status.json` in `/var/backups/masterdb/` and, for the app, `/var/lib/masterdb-backup/` (see below) |
| Timers | `masterdb-backup.timer`, `masterdb-restore-test.timer`; service `masterdb-backup-control` (units in `/etc/systemd/system/`) |

**The dumps are on the same server as the database.** If the VPS is lost, so are they.
A copy somewhere else is still to be set up (M0 follow-up).

All commands below run as root on the VPS (`ssh root@<vps>`).

#### Check that backups are running

```bash
systemctl list-timers 'masterdb-*'           # NEXT / LAST run of both timers
journalctl -u masterdb-backup -n 20          # last backup: "OK: masterdb-....dump, <size>, ..." and "kept N dump(s)"
journalctl -u masterdb-restore-test -n 20    # last restore test: ends with PASS or FAIL
systemctl --failed                           # a failed backup shows up here as masterdb-backup.service
ls -lh /var/backups/masterdb                 # the dumps; the newest should be from last night
```

Run either one by hand at any time (safe, read-only for the live database):

```bash
systemctl start masterdb-backup && journalctl -u masterdb-backup -n 5 --no-pager
masterdb-restore-test
```

A `FAIL` from the restore test saying the row counts differ right after a deploy that
added a migration is expected (the dump is older than the migration): run
`systemctl start masterdb-backup`, then `masterdb-restore-test` again.

#### status.json: what the app reads

After every run (successful or not) both scripts update `status.json` through
`masterdb-backup-status`, and the Backups page helper refreshes it after each action and
once a minute. **This file is how the app learns the backup state** (Backups page,
dashboard); the scripts and timers stay the engine that does the work. It holds no secrets
and no data from the database. It is written twice: next to the dumps, and to
`/var/lib/masterdb-backup/status.json` (folder 755), which `docker-compose.yml` mounts
**read-only** into the backend at `/run/masterdb-backup`. Example (shortened):

```json
{
  "lastBackup": { "startedAt": "2026-11-06T17:45:05Z", "finishedAt": "2026-11-06T17:45:07Z", "ok": true,
                  "file": "masterdb-20261106-184505.dump", "sizeBytes": 2503, "durationMs": 1491, "error": null },
  "retentionDays": 14,
  "lastRestoreTest": { "at": "2026-11-06T17:45:07Z", "ok": true,
                       "detail": "PASS: masterdb-20261106-184505.dump restored, flyway_schema_history rows 0 = live 0, 1 tables, 11s" },
  "schedule": { "backup": ["*-*-* 03:15:00"], "restoreTest": ["Sun *-*-* 04:00:00"] },
  "backupSchedule": { "schedule": "DAILY", "time": "03:15", "weekday": null },
  "paused": false, "nextRunAt": "2026-11-07T02:17:48Z", "offsite": null,
  "backups": [ { "file": "masterdb-20261106-184505.dump", "sizeBytes": 2503, "createdAt": "2026-11-06T17:45:06Z",
                 "kind": "NIGHTLY", "ok": true, "offsiteCopied": false } ],
  "updatedAt": "2026-11-06T17:45:18Z"
}
```

- Times are UTC (ISO-8601). `backups` is newest first and is re-read from the folder on every write.
- On a failed backup, `ok` is `false`, `file`/`sizeBytes` are `null` and `error` says why
  (details in `journalctl -u masterdb-backup`). `detail` of the restore test is its PASS/FAIL line.
- `retentionDays` comes from `/etc/masterdb-backup/backup.env` (default 14).
- `schedule` is read from the timers (`OnCalendar`, drop-in overrides included); `backupSchedule`
  is that read as DAILY/WEEKLY + time (null for a hand-made schedule it cannot read).
  `paused` = the backup timer is disabled; `nextRunAt` from `systemctl list-timers`.
- `offsite` stays `null` until an off-site copy exists (M10.6).
- Written atomically (temp file + rename), so a reader never sees half a file. The mount is the
  folder, not the file: a single-file bind mount would keep showing the old file after a rename.

```bash
jq . /var/backups/masterdb/status.json      # pretty-print it on the VPS
```

#### Backups page (M10.3–M10.5)

The app shows the backup state and lets the **Owner** act on it. **The app never runs a
command on the server.** An action is only a row in the table `backup_requests`
(`V23__backup_requests.sql`); `masterdb-backup-control` (a root service on the VPS) carries it
out and writes the result back.

```
Owner ──► API (202 + request row) ──► backup_requests (QUEUED)
                                            │  polled every 5 s through docker exec … psql
                                            ▼
          masterdb-backup-control (root): checks again, runs ONE allowlisted action
                                            │
               RUNNING → DONE / FAILED + message, activity-log entry, status.json refreshed
```

Why a table and not a request file: the container then needs **no writable folder on the
host at all**. The worst a compromised app can do is queue one of the seven actions; the
database constraints and the helper both check every value again.

| Call (all Owner only; others 403) | Does |
| --- | --- |
| `GET /api/v1/backups` | `{status, items, requests}`: state from `status.json`, the dumps (newest first), the last 20 requests |
| `POST /api/v1/backups/run` | A MANUAL backup now |
| `POST /api/v1/backups/pause` / `resume` | Disable / enable the scheduled backups (the timer) |
| `PUT /api/v1/backups/settings` `{schedule: DAILY\|WEEKLY, time: "HH:mm", weekday: MON..SUN\|null, retentionDays: 1..365}` | New schedule (timer drop-in) and retention |
| `DELETE /api/v1/backups/{id}` | Deletes one dump; 409 for the only one left |
| `POST /api/v1/backups/{id}/restore-test` | Restores it into a throwaway container (the live database is not touched) |
| `POST /api/v1/backups/{id}/restore` `{confirm: "<fileName>", code: "<6 digits>"}` | Restore over the live database (below) |

- Every action answers **202** with its request row
  `{id, action, backupId, status: QUEUED, message, createdAt, finishedAt, by}`. Poll `GET` for
  the outcome (usually seconds; a restore takes minutes).
- **One action at a time:** 409 `CONFLICT` while another is QUEUED or RUNNING (also enforced by
  a unique index).
- `{id}` is the file name without `.dump` (`masterdb-20261110-031702`, `...-manual`,
  `...-safety`); anything else, or one not in the current list, is 404.
- Every request is in the activity log (`BACKUP_REQUESTED`, and `BACKUP_REQUEST_FINISHED` from
  the helper with the outcome).

**Restore over the live database**: the typed `confirm` must equal the file name exactly
(400 `VALIDATION_FAILED`), and `code` must be a current authenticator code
(400 `INVALID_TWO_FACTOR_CODE`; a code works once). Both refusals are logged
(`BACKUP_RESTORE_REFUSED`). The helper then:

1. makes a **SAFETY** backup of the live database (fails → nothing changed);
2. stops the backend container (the site is down for a minute or more);
3. renames the live database to `masterdb_pre_restore_<time>` and restores the dump into a
   new `masterdb` (single transaction);
4. starts the backend and waits until `/actuator/health` is UP (Flyway may migrate an older
   dump forward);
5. on success drops the renamed original (the safety backup holds it). On **any failure** in
   3–4 it puts the renamed original back (or, if that is gone, restores the safety backup)
   and starts the app; the request says what happened.

The restore's own row did not exist when the dump was taken, so the helper writes it back
afterwards, and marks rows that were active in the dump as FAILED ("state from the restored
backup"). Everything else written after the dump, the activity log included, is gone: that is
what a restore means. If the server dies mid-restore, the helper finds its marker
(`/var/lib/masterdb-backup-control/`) at start and puts the original back.

The helper only ever runs these actions, with argument lists (no shell), and checks each
value again: request id digits only, backup a bare file name matching the pattern (never a
path; must be a real file in the backup folder), time `HH:MM`, weekday `MON`..`SUN`,
retention 1–365. Anything else: FAILED "refused: …", nothing run.

```bash
journalctl -u masterdb-backup-control -f                 # what the helper does, live
systemctl status masterdb-backup-control
python3 deploy/backup/test_masterdb_backup_control.py    # the helper's checks, on any PC
```

#### Installing the Backups page on the server

Once, after this change is merged; the deploy only updates the app. As root on the VPS, from
an up-to-date copy of `deploy/` (e.g. `scp -r deploy root@<vps>:/root/`):

1. Install the scripts, units and folders. Only the backup part, by hand (the whole
   `bash deploy/vps-setup.sh` does the same and more: apt upgrade, firewall, Caddy; safe to
   re-run, and it does not unpause a paused timer):
   ```bash
   cd /root/deploy/backup
   install -m 0755 masterdb-backup.sh /usr/local/sbin/masterdb-backup
   install -m 0755 masterdb-restore-test.sh /usr/local/sbin/masterdb-restore-test
   install -m 0755 masterdb-backup-status.py /usr/local/sbin/masterdb-backup-status
   install -m 0755 masterdb-backup-control.py /usr/local/sbin/masterdb-backup-control
   install -m 0644 masterdb-backup-control.service /etc/systemd/system/
   install -d -m 755 /var/lib/masterdb-backup /etc/masterdb-backup
   install -d -m 700 /var/lib/masterdb-backup-control
   systemctl daemon-reload
   masterdb-backup-status refresh && jq '.paused, .backupSchedule, (.backups|length)' /var/lib/masterdb-backup/status.json
   ```
2. Deploy the app (push to `main`): it brings `V23` and the read-only mount in
   `docker-compose.yml`. Check: `docker exec masterdb-backend ls -l /run/masterdb-backup/`.
3. Start the helper **after** the deploy (it waits for the `backup_requests` table):
   ```bash
   systemctl enable --now masterdb-backup-control
   journalctl -u masterdb-backup-control -n 5    # "database reachable, waiting for requests"
   ```
4. From the Backups page: Back up now → DONE; Test restore on it → DONE (PASS). A restore over
   live only when you mean it.

#### Restore manually: into a scratch database first

Always look at a backup in a separate database before touching the live one. The
scratch database lives in the same Postgres container, next to `masterdb`, and
the app never sees it.

1. Pick the dump (newest is last):
   ```bash
   ls -lh /var/backups/masterdb
   DUMP=/var/backups/masterdb/masterdb-20261106-031702.dump    # your file name
   ```
2. Create an empty scratch database and restore into it:
   ```bash
   docker exec masterdb-postgres createdb -U masterdb masterdb_restore
   docker exec -i masterdb-postgres pg_restore -U masterdb -d masterdb_restore \
     --no-owner --exit-on-error < "$DUMP"
   ```
   No output means it worked.
3. Look around:
   ```bash
   docker exec -it masterdb-postgres psql -U masterdb -d masterdb_restore
   #   \dt                                   list tables
   #   select count(*) from flyway_schema_history;
   #   \q                                    quit
   ```
4. Remove the scratch database when done:
   ```bash
   docker exec masterdb-postgres dropdb -U masterdb masterdb_restore
   ```

The scratch database needs about as much disk as the live one. `df -h /` shows what is free.

#### Restore over the live database (emergency only)

Use this when the live data is damaged or lost. It does **not** delete the damaged
database: it renames it out of the way, so you can still go back to it. Do the
scratch restore above first to be sure the dump is the one you want.

1. Pick the dump (as above) and stop the backend, so nothing writes while you work:
   ```bash
   DUMP=/var/backups/masterdb/masterdb-20261106-031702.dump    # your file name
   cd /opt/masterdb && docker compose stop backend
   ```
2. Rename the damaged database (the date in the name is today's):
   ```bash
   docker exec masterdb-postgres psql -U masterdb -d postgres -c \
     "select pg_terminate_backend(pid) from pg_stat_activity where datname = 'masterdb' and pid <> pg_backend_pid()"
   docker exec masterdb-postgres psql -U masterdb -d postgres -c \
     "alter database masterdb rename to masterdb_damaged_$(date +%Y%m%d)"
   ```
3. Create a new empty `masterdb` and restore the dump into it. `--single-transaction`
   means it either fully works or leaves the new database empty:
   ```bash
   docker exec masterdb-postgres createdb -U masterdb -O masterdb masterdb
   docker exec -i masterdb-postgres pg_restore -U masterdb -d masterdb \
     --no-owner --exit-on-error --single-transaction < "$DUMP"
   docker exec masterdb-postgres psql -U masterdb -d masterdb -c "select count(*) from flyway_schema_history"
   ```
4. Start the backend again and check it:
   ```bash
   docker compose start backend
   curl -s http://127.0.0.1:8080/actuator/health        # {"status":"UP"...}
   ```
   Everything written after the dump was taken is not in the restored database.
5. When you are sure the restored data is right (days later, not minutes), remove the
   damaged copy:
   ```bash
   docker exec masterdb-postgres psql -U masterdb -d postgres -l                      # lists masterdb_damaged_...
   docker exec masterdb-postgres dropdb -U masterdb masterdb_damaged_20261106          # its exact name
   ```

**Going back** (the restore was the wrong choice): stop the backend, rename the new
`masterdb` to `masterdb_restored_<date>`, rename `masterdb_damaged_<date>` back to
`masterdb`, start the backend.

**New server** (the VPS is gone): set it up with `deploy/vps-setup.sh`, deploy once
(CI) so the containers exist, copy a dump into `/var/backups/masterdb/` (from the
off-site copy), then steps 1 to 4 above. Do not skip step 2: the first deploy has
already created a nearly empty `masterdb` (Flyway), and it has to move out of the way.

### Deploy

Every push to `main` runs `.github/workflows/ci-cd.yml`: build and test, push the
image to `ghcr.io/norden-capital/masterdb-backend`, then deploy over SSH to
`/opt/masterdb` on the VPS. The server is prepared once with `deploy/vps-setup.sh`.

Repository secrets: `VPS_HOST`, `VPS_USER`, `VPS_SSH_KEY`, `POSTGRES_PASSWORD`.
Optional: `BOOTSTRAP_OWNER_EMAIL`, `BOOTSTRAP_OWNER_NAME`, `BOOTSTRAP_OWNER_PASSWORD`
(the first account; delete the password one once the Owner exists).
