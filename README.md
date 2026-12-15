# platform-bff

Backend-for-frontend of the platform's web apps. The web app shows its own sign-in form; this service signs the person in
at Keycloak, keeps the tokens server side and proxies the API, so the browser holds only an HttpOnly session cookie.

See [CLAUDE.md](CLAUDE.md) for the contract, the rules and the commands.

```powershell
copy .env.example .env     # then fill KEYCLOAK_CLIENT_SECRET and VALKEY_PASSWORD from the stack's settings
mvn spring-boot:run
```
