# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

`platform-bff`: the backend-for-frontend of the platform's web apps (today `FE/DASHBOARD/platform-agentweb`). Spring Boot 4.1 / Java 25, Maven (no wrapper; use the system `mvn`), a JVM container. It has three jobs and no business logic:

1. **Sign people in with the web app's own form.** `POST /bff/login` takes the e-mail and password, trades them for tokens at Keycloak (password grant, as its own confidential client `platform-bff`), and stores the tokens in the session. The person never sees a Keycloak screen, and the browser never holds a token.
2. **Hold the session.** An HttpOnly, `SameSite=Strict` cookie (`BFFSESSION`, path `/bff`) names a session in Valkey (Spring Session). Tokens are refreshed here.
3. **Proxy the API.** `/bff/api/**` is platform-core's `/api/**`, called with the session's bearer token. Only `/api/v1/` is reachable.

It owns no data and no infrastructure. Sessions are in the stack's Valkey, so any instance serves any request.

| What | Where |
|---|---|
| Keycloak client `platform-bff`, its secret, Valkey, the gateway route | `INFRA\platform-infra` |
| The API behind the proxy | `BE\platform-core` |
| The only browser client today | `FE\DASHBOARD\platform-agentweb` |

## Branches and pull requests

Always create the story branch `story/<KEY>` from the latest `origin/dev`, and open its pull request against `dev` (`gh pr create --base dev`). Never branch from or open a pull request against `main`. Commit, push and open pull requests only when asked.

## Commands

All commands are PowerShell, run from the repo root.

```powershell
mvn test                       # unit tests
mvn clean verify               # plus the *IT tests (Failsafe; needs Docker for a Valkey container)
mvn spring-boot:run            # on the host; needs .env (copy .env.example) and the local stack up
docker compose up -d --build   # as a container behind the gateway: the usual local way (stop any host process first)
```

Local: **run it as a container** unless platform-core also runs on the host. The platform-core container publishes no port, so a host process cannot reach it at `CORE_URL=http://localhost:8081` (sign-in then answers "not available"); the container reaches it by name. Start the stack (`scripts/up-local.sh --all` in `INFRA\platform-infra`), `platform-core`, then this service. The app is `http://agentweb.platform.localhost` (dashboard) with `/bff` routed here; `traefik/routes/platform-bff.yml` points that at the host process on `PORT` (8082). `KEYCLOAK_CLIENT_SECRET` and `VALKEY_PASSWORD` are the stack's values (never print them).

Stage (a server, not yet run against a real one): `docker compose -f docker-compose.yml -f docker-compose.stage.yml up -d --no-build`. The overlay takes a published image (`APP_IMAGE`), serves `/bff` on the dashboard's host name `APP_HOST` over HTTPS, uses the realm `platform`, sets `COOKIE_SECURE=true`, a memory limit and a restart policy, and limits `/bff/login` to 5 a minute per address. Security headers come from the gateway's entrypoint in `INFRA\platform-infra`.

## Contract (what the web app relies on)

| Call | Answer |
|---|---|
| `GET /bff/session` | always 200: `{"authenticated":false}` or `{"authenticated":true,"user":{id,name,email},"platformAdmin":bool}`; sets the `XSRF-TOKEN` cookie |
| `POST /bff/login` `{username,password}` | 200 as above; 401 `LOGIN_FAILED`; 400 malformed; 403 `ACCOUNT_NOT_ACTIVE`; 503 `SIGN_IN_UNAVAILABLE` |
| `POST /bff/logout` | 204, also without a session |
| `/bff/api/v1/**` | platform-core's status and body; 401 `SESSION_EXPIRED` when the session is gone |

Errors are RFC 9457 problems with a `code`. Every write (login and logout too) needs the `XSRF-TOKEN` cookie's value in `X-XSRF-TOKEN`, and an `Origin` (if sent) in `ALLOWED_ORIGINS`; otherwise 403.

## Rules that must not be relaxed

- **No token ever reaches the browser or a log**, and no password is logged or stored. `LoginRequest.toString()` hides its content; keep it so.
- **Only `invalid_grant` means a wrong password.** Any other Keycloak refusal is an outage of this service (503), never shown as a wrong password.
- **The proxy is an allow-list:** path under `/api/v1/` (checked on the raw text: no `..`, `%2e`, `%2f`, `//`, `;`), methods GET/POST/PUT/PATCH/DELETE, request headers `Accept`, `Content-Type`, `Idempotency-Key`, `X-Tenant-ID` only. The browser's `Authorization` and cookies are never forwarded, and upstream `Set-Cookie` never comes back. Requests over 64 KiB are refused.
- **A new session id at every sign-in** (session fixation).
- **No in-process state** (root contract): anything a second instance needs is in the session in Valkey.
- The gateway rate-limits `/bff/api/v1/memberships/lookup` (finding a person by whole e-mail, to add them) per source address, besides `/bff/login`; keep these limits in step in `docker-compose.yml` and `INFRA/platform-infra/traefik/routes/platform-bff.yml`. `docker-compose.stage.yml` is stricter on `/bff/login` on purpose (per minute, not per second).
- Settings come from the environment (`.env.example`), none in code. A new setting needs a placeholder in `application.properties` and a line in `.env.example` and `docker-compose.yml`.

## Known limits

- The password grant cannot do multi-factor, social login or required actions; a person who needs one is told "Wrong e-mail or password". Keycloak's brute-force lock (five wrong passwords) and the gateway's rate limit on `/bff/login` are the guards.
- Tokens are held in Valkey in plain form (internal network, password-protected). Encrypt them there before sharing that Valkey with anything else.
- No metrics or traces yet (health only); Prometheus and OpenTelemetry are to be added like `platform-core`.
- A native image is not built; the container is a JVM image.

## Tests

`BffIT` runs the whole service over HTTP with a real Valkey (Testcontainers) and fake Keycloak and platform-core servers it controls. Add a case there for every rule above.
