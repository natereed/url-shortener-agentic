# URL shortener

An HTTP API that turns long URLs into short codes and redirects visitors. It uses Java 25,
Spring Boot 4 and PostgreSQL 17. Click analytics are not part of this stage.

## Run it locally

```sh
docker compose up --build
```

This starts PostgreSQL and the service on <http://localhost:8080>, and applies the migrations.
The API key below comes from `compose.yaml` and is for local use only.

```sh
KEY=local-development-only-key-0123456789

# Create a link. The first one gets the code 1000.
curl -i localhost:8080/api/v1/links -H "X-API-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{"url": "https://example.com/articles/42?ref=newsletter"}'

# Create one with an alias and an expiry, safe to retry.
curl -i localhost:8080/api/v1/links -H "X-API-Key: $KEY" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: 7f3c1b1e' \
  -d '{"url": "https://example.com/spring-sale", "alias": "spring-sale", "expiresAt": "2030-04-01T00:00:00Z"}'

curl -i localhost:8080/spring-sale                                          # 302
curl -i localhost:8080/api/v1/links/spring-sale -H "X-API-Key: $KEY"        # details
curl -i -X DELETE localhost:8080/api/v1/links/spring-sale -H "X-API-Key: $KEY"
curl -i localhost:8080/spring-sale                                          # 410
```

Also available: `/v3/api-docs`, `/actuator/health` (with `/liveness` and `/readiness`) and
`/actuator/prometheus`. Restrict the last one to the internal network when you deploy.

## Test it

```sh
mvn verify        # needs Docker, for Testcontainers
mvn test -Pload   # latency at the required rates, over one million links
```

`OpenApiExportTest` writes the generated API document to `target/openapi.json`.

## Configure it

The service does not start unless these environment variables are set:

| Variable | Meaning |
|---|---|
| `SHORTENER_PUBLIC_BASE_URL` | Base of every short URL, such as `https://sho.rt` |
| `SHORTENER_DB_URL`, `SHORTENER_DB_USERNAME`, `SHORTENER_DB_PASSWORD` | PostgreSQL (JDBC URL) |
| `SHORTENER_VISITOR_HASH_SALT` | At least 32 random characters; used by analytics |

`SHORTENER_API_KEYS` holds comma-separated `name:key` entries. Generate keys randomly, for
example with `openssl rand -hex 32`; they need at least 32 characters. Changes apply at restart:

- A new key under an existing name replaces the old key and keeps its links.
- A name that is no longer listed is revoked.
- An empty list changes nothing, so rotate the last key rather than removing it.

Behind a proxy, set `SHORTENER_TRUSTED_PROXIES` to its addresses or CIDR ranges. Otherwise all
visitors share the proxy's rate limit. `src/main/resources/application.yaml` lists the other
settings and their defaults.

## Add analytics

Define a `ClickRecorder` bean. It replaces the no-op one, and `RedirectController` calls it once
for each `GET` that redirects. It must not block, and must not queue, store or log the raw
personal data in `Click`.
