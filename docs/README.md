# URL shortener

An HTTP service that turns long URLs into short codes, redirects visitors and reports click
analytics. It runs on Java 25, Spring Boot 4 and PostgreSQL 17.

- **Links:** API clients create, read and delete short links, with an optional custom alias. A link can
  expire at a fixed time, after a period without visits, or never.
- **Redirects:** anyone can follow `GET /{code}`, which answers with a 302 to the long URL.
- **Statistics:** the owner of a link can read its clicks per day, unique visitors and top referrers.

To run it in production, read [operations.md](operations.md) too. If you are coming from version 1.0,
see the [changelog](CHANGELOG.md) and [how to upgrade](operations.md#upgrading-from-10-to-11).

**Contents:** [Quick start](#quick-start) · [Running without Compose](#running-without-compose) ·
[Tests](#tests) · [Configuration](#configuration) · [API keys](#api-keys) · [API](#api) ·
[Click analytics](#click-analytics)

## Quick start

You need Docker with Compose, and port 8080 free. Run this from the repository root, where
`compose.yaml` is:

```sh
docker compose up --build
```

This builds the service, starts PostgreSQL, applies the database migrations and listens on
<http://localhost:8080>. In another terminal:

```sh
KEY=local-development-only-key-0123456789

curl -i localhost:8080/actuator/health
curl -i localhost:8080/api/v1/links -H "X-API-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{"url": "https://example.com/articles/42?ref=newsletter"}'
curl -i localhost:8080/1000
```

On an empty database the first generated code is `1000`.

`docker compose down` stops both containers and keeps the data. `docker compose down -v` also
**deletes the database**.

> Every credential in `compose.yaml` is a published development value. Never use them elsewhere.

## Running without Compose

You need JDK 25, Maven and a PostgreSQL 17 database. The database user must be allowed to create
tables, because the service applies its own migrations.

```sh
export SHORTENER_PUBLIC_BASE_URL=http://localhost:8080
export SHORTENER_DB_URL=jdbc:postgresql://localhost:5432/shortener
export SHORTENER_DB_USERNAME=shortener
export SHORTENER_DB_PASSWORD='<password>'
export SHORTENER_VISITOR_HASH_SALT="$(openssl rand -hex 32)"   # keep this value, see below
export SHORTENER_API_KEYS="web:$(openssl rand -hex 32)"

mvn package -DskipTests
java -jar target/url-shortener-1.1.0.jar
```

The database must be reachable at startup, or the process exits.

## Tests

```sh
mvn verify        # needs Docker, for Testcontainers
mvn test -Pload   # latency tests with one million links and one million clicks
```

## Configuration

Settings come from environment variables. An invalid value stops the service at startup, with a
message that names the setting. Secrets are not printed.

`compose.yaml` sets only the required variables and `SHORTENER_API_KEYS`. To change anything else
there, add the variable under `services.shortener.environment`; variables in your shell are not
passed through.

**Formats.** Durations take a unit, such as `500ms`, `5s`, `24h` or `90d`. A bare number means
milliseconds. Sizes also take a unit, such as `16KB`; a bare number means bytes.

### Required

| Environment variable | Property | Meaning |
|---|---|---|
| `SHORTENER_PUBLIC_BASE_URL` | `shortener.public-base-url` | Start of every short URL, such as `https://sho.rt`. An `http` or `https` URL without user, query or fragment. Links to its host are rejected. If it has a path, your proxy must remove that path, because the service answers at `/{code}` |
| `SHORTENER_DB_URL` | `shortener.database.url` | JDBC URL, such as `jdbc:postgresql://db:5432/shortener` |
| `SHORTENER_DB_USERNAME` | `shortener.database.username` | Database user |
| `SHORTENER_DB_PASSWORD` | `shortener.database.password` | Database password |
| `SHORTENER_VISITOR_HASH_SALT` | `shortener.visitor-hash-salt` | Secret of at least 32 characters that keys the visitor hash. Keep it stable: after a change, returning visitors count as new |

### Links and access

| Environment variable | Property | Default | Meaning |
|---|---|---|---|
| `SHORTENER_API_KEYS` | `shortener.api-keys` | empty | Comma-separated `name:key` entries. See [API keys](#api-keys) |
| `SHORTENER_DEFAULT_LINK_EXPIRY` | `shortener.default-link-expiry` | empty | Fixed expiry for new links that do not specify `expiresAt`, including links with idle expiry. Empty means no fixed expiry |
| `SHORTENER_IDLE_EXPIRY_GRACE_PERIOD` | `shortener.idle-expiry.grace-period` | `10m` | How long a link with [idle expiry](#idle-expiry) still works after its idle deadline. From `1m` to `30d`. Use the same value on every instance. See [how to choose it](operations.md#choosing-the-grace-period) |
| `SHORTENER_IDEMPOTENCY_RETENTION` | `shortener.idempotency-retention` | `24h` | How long an `Idempotency-Key` is remembered |
| `SHORTENER_REQUEST_BODY_LIMIT` | `shortener.request-body-limit` | `16KB` | Largest request body under `/api/v1` |
| `SHORTENER_TRUSTED_PROXIES` | `shortener.trusted-proxies` | empty | Comma-separated addresses or CIDR ranges whose `X-Forwarded-For` is believed. **Set this behind a proxy**, or all visitors share one rate limit and count as one address in statistics |
| `SHORTENER_CREATE_TRANSACTION_TIMEOUT` | `shortener.create.transaction-timeout` | `5s` | Time limit for a create's transaction, and separately for waiting to start one. At least `1s` |
| `SHORTENER_CREATE_MAX_CONCURRENT` | `shortener.create.max-concurrent` | `10` | Creates that may use the database at once |

### Rate limits

Each limit is per instance and also the size of the burst that a client may send at once.

| Environment variable | Property | Default | Meaning |
|---|---|---|---|
| `SHORTENER_API_KEY_LIMIT` | `shortener.rate-limit.api-key-per-minute` | `100` | Management requests per API key per minute |
| `SHORTENER_REDIRECT_LIMIT` | `shortener.rate-limit.redirect-per-minute` | `300` | Public requests per client IP per minute. IPv6 addresses in the same /64 share a limit |
| `SHORTENER_MAX_CLIENT_BUCKETS` | `shortener.rate-limit.max-client-buckets` | `100000` | Client IPs tracked at once |

### Clicks and statistics

| Environment variable | Property | Default | Meaning |
|---|---|---|---|
| `SHORTENER_CLICK_QUEUE_CAPACITY` | `shortener.clicks.queue-capacity` | `10000` | Clicks held in memory. When full, new clicks are dropped |
| `SHORTENER_CLICK_BATCH_SIZE` | `shortener.clicks.batch-size` | `500` | Clicks per insert. At most the queue capacity |
| `SHORTENER_CLICK_FLUSH_INTERVAL` | `shortener.clicks.flush-interval` | `1s` | Longest wait before a partial batch is written |
| `SHORTENER_CLICK_INSERT_ATTEMPTS` | `shortener.clicks.insert-attempts` | `3` | Attempts before a batch is dropped |
| `SHORTENER_CLICK_RETRY_DELAY` | `shortener.clicks.retry-delay` | `500ms` | Wait after the first failure. Doubles each time |
| `SHORTENER_CLICK_DRAIN_LIMIT` | `shortener.clicks.drain-limit` | `30s` | Longest time shutdown spends writing queued clicks and, at the same time, visits to links with idle expiry. More than `35s` has no effect unless you also raise [Spring's limit](operations.md#deployment-checklist) |
| `SHORTENER_STATS_MAX_CONCURRENT` | `shortener.stats.max-concurrent` | `4` | Statistics requests that may run at once |
| `SHORTENER_STATS_MAX_CONCURRENT_PER_KEY` | `shortener.stats.max-concurrent-per-key` | `2` | The same, for one API key |
| `SHORTENER_STATS_PERMIT_TIMEOUT` | `shortener.stats.permit-timeout` | `1s` | How long a statistics request waits for its turn before a 503 |
| `SHORTENER_STATS_QUERY_TIMEOUT` | `shortener.stats.query-timeout` | `5s` | Limit for all queries of one statistics request. At least `1s` |

### Database connections and HTTP

| Environment variable | Property | Default | Meaning |
|---|---|---|---|
| `SHORTENER_DB_POOL_SIZE` | `shortener.database.pool-size` | `20` | Most connections per instance |
| `SHORTENER_DB_POOL_TIMEOUT` | `shortener.database.pool-timeout` | `1s` | Longest wait for a connection. The pool rejects values below `250ms` |
| `SHORTENER_DB_CONNECT_TIMEOUT` | `shortener.database.connect-timeout` | `2s` | Opening a connection. At least `1s` |
| `SHORTENER_DB_SOCKET_TIMEOUT` | `shortener.database.socket-timeout` | `10s` | Waiting for any database reply, **including during migrations**. Keep it above the query timeouts. At least `1s` |
| `SHORTENER_DB_QUERY_TIMEOUT` | `shortener.database.query-timeout` | `2s` | One query, except where a create or statistics timeout applies. At least `1s` |
| `SERVER_PORT` | `server.port` | `8080` | HTTP port. In Compose, change the port mapping too |
| `SHORTENER_HTTP_CONNECTION_TIMEOUT` | `server.tomcat.connection-timeout` | `10s` | Closes connections that are slow to send a request |

The create, statistics, connect, socket and query timeouts use whole seconds, so fractions are
dropped.

`application.yaml` also fixes some framework settings. The most relevant: graceful shutdown waits up
to `35s` for running requests, then up to `35s` for the background writers, and only the `health` and `prometheus` Actuator endpoints are exposed.

## API keys

There is no API for managing keys. You configure them as `name:key` entries and restart:

```sh
SHORTENER_API_KEYS="web:$(openssl rand -hex 32),reports:$(openssl rand -hex 32)"
```

- A **name** has 1 to 100 letters, digits, `.`, `_` or `-`. It owns the links, and appears in the logs.
- A **key** has at least 32 printable ASCII characters, without spaces or commas.
- Names and keys must each be unique in the list.

Clients send the key in the `X-API-Key` header. The database stores only its SHA-256 hash, so a lost
key cannot be recovered, only replaced.

At startup, the service makes the database match the list:

| Change to the list | Effect |
|---|---|
| New name | The key is added |
| New key for an existing name | The old key stops working at once. The name keeps its links |
| Name removed | Its key is revoked. Its links **keep redirecting**, but nobody can manage them |
| Removed name added again | It works again, with its old links |
| List empty | **Nothing changes**, and a warning is logged. You cannot revoke the last key this way, only replace it |

A name has one key at a time, so a rotation has no period in which both keys work. All instances
share the database, so the first one to start with a new list changes the keys for all of them.

A link belongs to the name that created it. To every other key it looks like a link that does not
exist (404).

## API

| Operation | Purpose | API key |
|---|---|---|
| [`POST /api/v1/links`](#create-a-link) | Create a link | Yes |
| [`GET /api/v1/links/{code}`](#get-a-links-details) | Read a link | Yes |
| [`GET /api/v1/links/{code}/stats`](#get-a-links-statistics) | Read click statistics | Yes |
| [`DELETE /api/v1/links/{code}`](#delete-a-link) | Delete a link | Yes |
| [`GET /{code}`](#follow-a-link) | Redirect a visitor | No |

The running service publishes its OpenAPI document at `/v3/api-docs`, without authentication.

The examples use the quick start's `KEY`. Responses are formatted for reading and show only the
relevant headers. Your codes and times will differ.

Every response has an `X-Request-Id` header. You can send your own, of up to 64 letters, digits, `.`,
`_` or `-`. Any other value is replaced.

### Create a link

```sh
curl -i localhost:8080/api/v1/links \
  -H "X-API-Key: $KEY" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: 7f3c1b1e-52a4-4a0e-9c1d-0d3f6b8e2a11' \
  -d '{"url": "https://example.com/spring-sale", "alias": "spring-sale", "expiresAt": "2030-04-01T00:00:00Z"}'
```

```
HTTP/1.1 201
Content-Type: application/json

{
  "code": "spring-sale",
  "shortUrl": "http://localhost:8080/spring-sale",
  "url": "https://example.com/spring-sale",
  "createdAt": "2030-01-15T09:30:00.123456Z",
  "expiresAt": "2030-04-01T00:00:00Z"
}
```

| Field | Required | Rules |
|---|---|---|
| `url` | Yes | `http` or `https`, at most 2,048 printable ASCII characters, no backslashes. No user information, no `%` in the host, and not this service's own host. The service never contacts the URL |
| `alias` | No | 3 to 32 letters, digits, `-` or `_`. Case-sensitive. Not one of `api`, `actuator`, `health`, `metrics`, `docs`, `swagger-ui`, `v3`, `static`, `admin`, `login`, `error`, `webjars`, in any case |
| `expiresAt` | No | In the future, with seconds and a UTC offset, such as `2030-04-01T00:00:00Z` or `2030-04-01T02:00:00+02:00` |
| `idleExpiryDays` | No | A whole number from 1 to 365, as a JSON number. The link expires after this many days without a visit. See [Idle expiry](#idle-expiry) |

`null` means the same as leaving a field out. Unknown fields are ignored.

**Without an alias**, the service generates a code. If the same API key already has an active link
with a generated code for the same URL, it returns that link with **200** instead. That link keeps its
own expiry settings, whatever the new request asks for.

The comparison ignores the case of the scheme and host, and a default port. Everything else counts,
including the fragment: `/guide#install`, `/guide#usage`, `/guide#` and `/guide` get four different links.

**With an alias**, there is no such check. If the code was ever used, by any key, the result is 409
`alias-taken`. Codes of expired and deleted links are never released.

**Safe retries.** Send an `Idempotency-Key` of 1 to 255 printable ASCII characters:

- The same key with the same `url`, `alias`, `expiresAt` and `idleExpiryDays` returns the original
  status and body, even if the link has since expired or been deleted.
- The same key with different values gives 422 `idempotency-key-reused`.
- If the first request is still running, the result is 409 `idempotency-in-progress`. Retry shortly.
- Only successful creates are remembered, so after an error you can correct the body and reuse the key.

> Generated codes are sequential, so anyone can guess them. Do not rely on a short link to keep its
> destination secret.

### Idle expiry

A link created with `idleExpiryDays` expires when nobody has visited it for that many days:

```sh
curl -i localhost:8080/api/v1/links -H "X-API-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{"url": "https://example.com/guide#install", "idleExpiryDays": 30}'
```

```
HTTP/1.1 201
Content-Type: application/json

{
  "code": "1001",
  "shortUrl": "http://localhost:8080/1001",
  "url": "https://example.com/guide#install",
  "createdAt": "2030-01-15T09:30:00.123456Z",
  "expiresAt": null,
  "idleExpiryDays": 30,
  "idleExpiresAt": "2030-02-14T09:30:00.123456Z"
}
```

`idleExpiresAt` is the idle deadline: when the link expires if it is not visited again. If somebody
follows the link on 1 February at 12:00 UTC, `GET /api/v1/links/1001` then shows:

```
{
  "code": "1001",
  "shortUrl": "http://localhost:8080/1001",
  "url": "https://example.com/guide#install",
  "createdAt": "2030-01-15T09:30:00.123456Z",
  "expiresAt": null,
  "idleExpiryDays": 30,
  "idleExpiresAt": "2030-03-03T12:00:00Z",
  "status": "active"
}
```

- **What counts as a visit:** every `GET /{code}` that is answered with 302, including bots and link
  previews. `HEAD` requests, reading the details or statistics, and creating the same URL again do not
  count.
- **A day** is 24 hours. The first period starts when the link is created.
- **With a fixed expiry too**, from `expiresAt` or the configured default, the link expires at
  whichever comes first. `idleExpiresAt` never shows a later time than `expiresAt`, and visits never
  change `expiresAt`.
- **Grace period:** the link still works for 10 minutes after its idle deadline, because visits are
  stored in the background. During that time `idleExpiresAt` is in the past while `status` is still
  `active`. A visit then restarts the period, except in about the last 5 seconds. There is no grace
  period after `expiresAt`.
- **Delay:** a visit normally shows in `idleExpiresAt` after about a second.
- **Once expired**, the link answers 410 like any other expired link, and later visits do not revive it.
  Its code stays taken, and its details and statistics stay readable.

The setting cannot be changed after the link is created. Links without it do not have the fields
`idleExpiryDays` and `idleExpiresAt` in any response. An invalid value gives a 400 `validation-error`
with the message `must be a whole number from 1 to 365`.

In rare cases a link in use can expire early, for example after a long database problem. See
[operations.md](operations.md#how-links-in-use-can-expire-early).

### Get a link's details

```sh
curl -i localhost:8080/api/v1/links/spring-sale -H "X-API-Key: $KEY"
```

```
HTTP/1.1 200
Content-Type: application/json

{
  "code": "spring-sale",
  "shortUrl": "http://localhost:8080/spring-sale",
  "url": "https://example.com/spring-sale",
  "createdAt": "2030-01-15T09:30:00.123456Z",
  "expiresAt": "2030-04-01T00:00:00Z",
  "status": "active"
}
```

`status` is `active`, `expired` or `deleted`. A deleted link is always `deleted`, even after its expiry.
A link with [idle expiry](#idle-expiry) also shows `idleExpiryDays` and `idleExpiresAt`.

A code that does not exist, or that belongs to another key, gives 404. The same applies to statistics
and deletion:

```sh
curl -i localhost:8080/api/v1/links/unknown-code -H "X-API-Key: $KEY"
```

```
HTTP/1.1 404
Content-Type: application/problem+json

{
  "type": "urn:shortener:problem:link-not-found",
  "title": "Link not found",
  "status": 404,
  "detail": "No link was found for this code.",
  "instance": "/api/v1/links/unknown-code"
}
```

### Get a link's statistics

```sh
curl -i "localhost:8080/api/v1/links/spring-sale/stats?from=2030-01-15&to=2030-01-17" \
  -H "X-API-Key: $KEY"
```

```
HTTP/1.1 200
Content-Type: application/json

{
  "code": "spring-sale",
  "from": "2030-01-15",
  "to": "2030-01-17",
  "totalClicks": 17,
  "uniqueVisitors": 9,
  "clicksPerDay": [
    {"date": "2030-01-15", "clicks": 12},
    {"date": "2030-01-16", "clicks": 0},
    {"date": "2030-01-17", "clicks": 5}
  ],
  "topReferrers": [
    {"host": "news.example.org", "clicks": 8},
    {"host": "www.example.net", "clicks": 3}
  ],
  "directClicks": 6
}
```

`from` and `to` are UTC days in the form `YYYY-MM-DD`, both inclusive, at most 366 days in total:

| Given | Period |
|---|---|
| Neither | Today and the 29 days before it |
| Only `to` | The 30 days ending on `to` |
| Only `from` | From `from` to today |

`topReferrers` has at most 10 hosts. `directClicks` counts clicks without a usable referrer.
Statistics stay available after a link expires or is deleted.

An invalid period gives 400. It is checked before the link is looked up, so the result is the same
whether or not the code exists:

```sh
curl -i "localhost:8080/api/v1/links/1000/stats?from=2030-01-17&to=2030-01-15" \
  -H "X-API-Key: $KEY"
```

```
HTTP/1.1 400
Content-Type: application/problem+json

{
  "type": "urn:shortener:problem:validation-error",
  "title": "Validation failed",
  "status": 400,
  "detail": "One or more values are invalid.",
  "instance": "/api/v1/links/1000/stats",
  "errors": [
    {"field": "from", "message": "must not be later than to"}
  ]
}
```

### Delete a link

```sh
curl -i -X DELETE localhost:8080/api/v1/links/spring-sale -H "X-API-Key: $KEY"
```

```
HTTP/1.1 204
```

The short URL then answers 410. The link's details and statistics stay readable, and there is no way
to undo the deletion through the API. Deleting it again also gives 204 and keeps the original
deletion time.

### Follow a link

```sh
curl -i localhost:8080/1000
```

```
HTTP/1.1 302
Location: https://example.com/articles/42?ref=newsletter
Cache-Control: no-store
```

An unknown code gives 404, and an expired or deleted link gives 410. `HEAD` gives the same status and
headers as `GET` but records no click and is not a visit for [idle expiry](#idle-expiry).

### Errors

Every error is an [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem with the content type
`application/problem+json`, whatever the `Accept` header:

```sh
curl -i localhost:8080/api/v1/links -H "X-API-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{"url": "ftp://example.com/file", "alias": "admin"}'
```

```
HTTP/1.1 400
Content-Type: application/problem+json

{
  "type": "urn:shortener:problem:validation-error",
  "title": "Validation failed",
  "status": 400,
  "detail": "One or more values are invalid.",
  "instance": "/api/v1/links",
  "errors": [
    {"field": "url", "message": "must use the http or https scheme"},
    {"field": "alias", "message": "is a reserved word"}
  ]
}
```

Only `validation-error` has `errors`. Clients should act on `type`, because the texts may change:

| Status | `type`, after `urn:shortener:problem:` | Meaning |
|---|---|---|
| 400 | `validation-error` | A field, date or `Idempotency-Key` is invalid |
| 400 | `malformed-request` | The body is not a JSON object, or the HTTP request or its path is invalid |
| 401 | `unauthorized` | The API key is missing, unknown or revoked |
| 404 | `link-not-found` | No such link, or it belongs to another key |
| 404 | `not-found` | No such path |
| 405 | `method-not-allowed` | See the `Allow` header |
| 406 | `not-acceptable` | `Accept` rules out `application/json` |
| 409 | `alias-taken` | Choose another alias |
| 409 | `idempotency-in-progress` | Retry shortly with the same key and body |
| 410 | `link-gone` | The link has expired or was deleted |
| 413 | `content-too-large` | The body exceeds the limit |
| 415 | `unsupported-media-type` | Send `Content-Type: application/json` |
| 422 | `idempotency-key-reused` | Use a new `Idempotency-Key` |
| 429 | `rate-limited` | Wait for the seconds in `Retry-After` |
| 500 | `internal-error` | Unexpected. Report the `X-Request-Id` |
| 503 | `service-unavailable` | The database is unavailable or slow, or too many creates or statistics requests are running. Wait for the seconds in `Retry-After`, always 5 |

**Codes that cannot exist.** A value that does not have the shape of a code gets 404, like an unknown
code. The exception is a path that the service rejects as unsafe before it looks at the code, which gets
400 `malformed-request`. That includes any path with an encoded slash (`/a%2Fb`), backslash (`%5C`),
full stop (`%2E`) or null character (`%00`). Under `/api/v1` this happens before the API key is checked.

**What counts towards the rate limits.** All of a key's management requests share one limit, and
failed ones count too. The limit per client IP covers every public path except those under
`/actuator/` and `/v3/`, so 404s and 410s count. Requests with an invalid API key are not limited.

## Click analytics

A redirect puts its click on a queue in memory and does not wait for the database. A background thread
writes the queue every second, or sooner if 500 clicks are waiting, so clicks usually appear in
statistics after about a second.

- **Privacy:** the service stores the link, the time, the referrer's host, and a salted hash of the
  visitor's IP address and user agent. It never stores the raw address, user agent or full referrer.
  For a link with idle expiry it also stores the time of the latest visit.
- **Accuracy:** clicks can be lost under overload, in a database outage or in a crash, and in rare
  cases a retry can store them twice. Do not bill from these figures. See
  [operations.md](operations.md#how-clicks-are-lost).
- **Unique visitors** is an estimate. People behind one address with the same browser count as one
  visitor, and one person on two networks counts as two.
- **Retention:** clicks are kept forever. The service has no cleanup for them.
