# URL shortener

An HTTP service that turns long URLs into short codes, redirects visitors and reports click
analytics. It runs on Java 25, Spring Boot 4 and PostgreSQL 17.

- **Links:** API clients create, read and delete short links, with an optional custom alias. A link can
  expire at a fixed time, after a period without visits, or never.
- **Redirects:** anyone can follow `GET /{code}`, which answers with a 302 to the long URL.
- **Statistics:** the owner of a link can read its clicks per day, unique visitors and top referrers.
- **Blocking:** an operator of the service can stop a link, or everything an API key creates, and undo it.

To run it in production, read [operations.md](operations.md) too. If you are coming from version 1.1,
see the [changelog](CHANGELOG.md) and [how to upgrade](operations.md#upgrading-from-11-to-12).

**Contents:** [Quick start](#quick-start) · [Running without Compose](#running-without-compose) ·
[Tests](#tests) · [Configuration](#configuration) · [API keys](#api-keys) ·
[Operator keys](#operator-keys) · [API](#api) · [Operator API](#operator-api) ·
[Click analytics](#click-analytics)

## Quick start

You need Docker with Compose, and port 8080 free. Run this from the repository root. `compose.yaml` is in
the `service/` folder, and every `docker compose` command must run there:

```sh
cd service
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
tables, because the service applies its own migrations. Run this in the `service/` folder:

```sh
export SHORTENER_PUBLIC_BASE_URL=http://localhost:8080
export SHORTENER_DB_URL=jdbc:postgresql://localhost:5432/shortener
export SHORTENER_DB_USERNAME=shortener
export SHORTENER_DB_PASSWORD='<password>'
export SHORTENER_VISITOR_HASH_SALT="$(openssl rand -hex 32)"   # keep this value, see below
export SHORTENER_API_KEYS="web:$(openssl rand -hex 32)"
export SHORTENER_OPERATOR_KEYS="alex:$(openssl rand -hex 32)"  # optional, for blocking links

mvn package -DskipTests
java -jar target/url-shortener-1.2.0.jar
```

The database must be reachable at startup, or the process exits.

## Tests

Run these in the `service/` folder:

```sh
mvn verify        # needs Docker, for Testcontainers
mvn test -Pload   # latency tests with one million links and one million clicks
```

## Configuration

Settings come from environment variables. An invalid value stops the service at startup, with a
message that names the setting. Secrets are not printed.

`compose.yaml` sets only the required variables, `SHORTENER_API_KEYS` and `SHORTENER_OPERATOR_KEYS`. To
change anything else there, add the variable under `services.shortener.environment`; variables in your shell are not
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
| `SHORTENER_OPERATOR_KEYS` | `shortener.operator.keys` | empty | Comma-separated `name:key` entries that may block and unblock. Empty means that nobody can. See [Operator keys](#operator-keys) |
| `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` | `shortener.operator.unblock-timeout` | `60s` | Time limit for unblocking an API key. If it is exceeded, the key stays blocked. At least `1s`. See [when to raise it](operations.md#unblocking-a-key-fails-or-takes-long) |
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

The create, statistics, unblock, connect, socket and query timeouts use whole seconds, so fractions are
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
| Name removed | Its key is revoked. Its links **keep redirecting**, but no API client can manage them. To stop the links too, an operator must [block the key](#operator-api) |
| Removed name added again | It works again, with its old links |
| List empty | **Nothing changes**, and a warning is logged. You cannot revoke the last key this way, only replace it |

A name has one key at a time, so a rotation has no period in which both keys work. All instances
share the database, so the first one to start with a new list changes the keys for all of them.

A link belongs to the name that created it. To every other key it looks like a link that does not
exist (404).

None of these changes removes a block. A blocked name stays blocked when its key is replaced, revoked or
added again.

## Operator keys

Operator keys authorize blocking, unblocking and looking up blocks, and nothing else. They are configured
like API keys, in a separate list, and take effect at restart:

```sh
SHORTENER_OPERATOR_KEYS="alex:$(openssl rand -hex 32),sam:$(openssl rand -hex 32)"
```

Names and keys follow the same rules as [API keys](#api-keys). Operators send the key in the
`X-Operator-Key` header. The differences:

- **Give each operator their own key.** Its name is stored with every action, and is the only record of who
  acted.
- **An operator key is not an API key.** Neither works in place of the other. The service does not start if
  an operator key is also an API key, whether configured or still in the database, even a revoked one.
- **Each instance uses its own list,** kept in memory only as hashes and never in the database. A new or
  withdrawn key therefore takes effect on each instance when that instance restarts.
- **An empty list withdraws every operator key.** The service then runs as usual, answers every operator
  request with 401, and logs a warning at startup.

## API

| Operation | Purpose | API key |
|---|---|---|
| [`POST /api/v1/links`](#create-a-link) | Create a link | Yes |
| [`GET /api/v1/links/{code}`](#get-a-links-details) | Read a link | Yes |
| [`GET /api/v1/links/{code}/stats`](#get-a-links-statistics) | Read click statistics | Yes |
| [`DELETE /api/v1/links/{code}`](#delete-a-link) | Delete a link | Yes |
| [`GET /{code}`](#follow-a-link) | Redirect a visitor | No |

Operators have six more operations, which need an operator key instead. See [Operator API](#operator-api).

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
own expiry settings, whatever the new request asks for. A [blocked link](#blocked-links) is returned in the
same way, and stays blocked.

The comparison ignores the case of the scheme and host, and a default port. Everything else counts,
including the fragment: `/guide#install`, `/guide#usage`, `/guide#` and `/guide` get four different links.

**With an alias**, there is no such check. If the code was ever used, by any key, the result is 409
`alias-taken`. Codes of expired, blocked and deleted links are never released.

**Safe retries.** Send an `Idempotency-Key` of 1 to 255 printable ASCII characters:

- The same key with the same `url`, `alias`, `expiresAt` and `idleExpiryDays` returns the original
  status and body, even if the link has since expired or been blocked or deleted.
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
- **While an operator blocks the link**, it does not expire through lack of use. `idleExpiresAt` keeps
  showing the deadline from before the block, which can pass. When the block is removed, a full new period
  starts. See [Blocked links](#blocked-links).

The setting cannot be changed after the link is created. Links without it do not have the fields
`idleExpiryDays` and `idleExpiresAt` in any response. An invalid value gives a 400 `validation-error`
with the message `must be a whole number from 1 to 365`.

In rare cases a link in use can expire early, for example after a long database problem. See
[operations.md](operations.md#how-links-in-use-can-expire-early).

### Blocked links

An operator of the service can block a link that you own, or everything your API key has created and will
create. Nothing notifies you. You see it in the `status` of the link's details, which has the value
`blocked` since version 1.2:

```sh
curl -i localhost:8080/api/v1/links/1002 -H "X-API-Key: $KEY"
```

```
HTTP/1.1 200
Content-Type: application/json

{
  "code": "1002",
  "shortUrl": "http://localhost:8080/1002",
  "url": "https://example.com/offers",
  "createdAt": "2030-01-15T09:30:00.123456Z",
  "expiresAt": null,
  "status": "blocked"
}
```

> If your client only knows `active`, `expired` and `deleted`, make it accept `blocked` before the service
> is upgraded to 1.2.

Visitors get the same 410 as for an expired or deleted link, without a hint that it is blocked:

```sh
curl -i localhost:8080/1002
```

```
HTTP/1.1 410
Content-Type: application/problem+json

{
  "type": "urn:shortener:problem:link-gone",
  "title": "Link no longer available",
  "status": 410,
  "detail": "This link has expired or was deleted.",
  "instance": "/1002"
}
```

- **What still works:** you can read the link's details and statistics, and delete it. The API does not tell
  you why it is blocked, by whom, or whether the block is on the link or on your key. Ask the operator.
- **Shortening the URL again** without an alias returns the blocked link with 200. The response has no
  `status`, so it looks like that of any existing link:

  ```sh
  curl -i localhost:8080/api/v1/links -H "X-API-Key: $KEY" -H 'Content-Type: application/json' \
    -d '{"url": "https://example.com/offers"}'
  ```

  ```
  HTTP/1.1 200
  Content-Type: application/json

  {
    "code": "1002",
    "shortUrl": "http://localhost:8080/1002",
    "url": "https://example.com/offers",
    "createdAt": "2030-01-15T09:30:00.123456Z",
    "expiresAt": null
  }
  ```

- **If your API key is blocked**, it still authenticates and creates links with the usual 201, but they do
  not redirect. Again, only the details show it. If all your new links answer 410, check one's `status`.
- **When the last block is removed**, the link redirects again, unless you deleted it, its `expiresAt` has
  passed, or it had already expired when it was blocked. `expiresAt` keeps running during a block.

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

`status` is `active`, `expired`, `deleted` or [`blocked`](#blocked-links). If several apply, `deleted` comes
first, then `blocked`, then `expired`. A link with [idle expiry](#idle-expiry) also shows `idleExpiryDays` and `idleExpiresAt`.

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
Statistics stay available after a link expires or is blocked or deleted.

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

An unknown code gives 404, and an expired, blocked or deleted link gives 410. `HEAD` gives the same status and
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
| 401 | `unauthorized` | The API key is missing, unknown or revoked. In the operator API, the operator key is missing or unknown |
| 404 | `link-not-found` | No such link, or it belongs to another key |
| 404 | `key-not-found` | Operator API only: no API key has this name |
| 404 | `not-found` | No such path |
| 405 | `method-not-allowed` | See the `Allow` header |
| 406 | `not-acceptable` | `Accept` rules out `application/json` |
| 409 | `alias-taken` | Choose another alias |
| 409 | `idempotency-in-progress` | Retry shortly with the same key and body |
| 410 | `link-gone` | The link has expired, was deleted or is blocked |
| 413 | `content-too-large` | The body exceeds the limit |
| 415 | `unsupported-media-type` | Send `Content-Type: application/json` |
| 422 | `idempotency-key-reused` | Use a new `Idempotency-Key` |
| 429 | `rate-limited` | Wait for the seconds in `Retry-After` |
| 500 | `internal-error` | Unexpected. Report the `X-Request-Id` |
| 503 | `service-unavailable` | The database is unavailable or slow, too many creates or statistics requests are running, or another operator action holds the same link or key. Wait for the seconds in `Retry-After`, always 5 |

**Codes that cannot exist.** A value that does not have the shape of a code gets 404, like an unknown
code. The exception is a path that the service rejects as unsafe before it looks at the code, which gets
400 `malformed-request`. That includes any path with an encoded slash (`/a%2Fb`), backslash (`%5C`),
full stop (`%2E`) or null character (`%00`). Under `/api/v1` this happens before the API key or operator key is checked.

**What counts towards the rate limits.** All of a key's management requests share one limit, and
failed ones count too. The limit per client IP covers every public path except those under
`/actuator/` and `/v3/`, so 404s and 410s count. Requests with an invalid API key are not limited, and neither is the operator API.

## Operator API

For people who run the service, not for API clients. The [runbook](operations.md#a-harmful-link-is-reported)
says when and how to use it. Every operation needs an [operator key](#operator-keys) in `X-Operator-Key`.

| Operation | Purpose | Input |
|---|---|---|
| `GET /api/v1/operator/links` | Look up a link's blocks | `?code=` |
| `POST /api/v1/operator/links/block` | Block a link | `code`, `reason` |
| `POST /api/v1/operator/links/unblock` | Remove the block on a link | `code`, `reason` |
| `GET /api/v1/operator/keys` | Look up an API key's block | `?name=` |
| `POST /api/v1/operator/keys/block` | Block everything an API key has created and will create | `name`, `reason` |
| `POST /api/v1/operator/keys/unblock` | Remove the block on an API key | `name`, `reason` |

- `code` is the last part of the short URL. The link can belong to any key and have any status.
- `name` is the API key's configured name, **never the key itself**. It can be a revoked key.
- `reason` is required: 1 to 500 characters, not blank and without null characters. It is kept forever and
  other operators can read it, so leave out personal data.

**Block a link:**

```sh
OPERATOR_KEY=local-development-only-operator-key-0123456789

curl -i localhost:8080/api/v1/operator/links/block \
  -H "X-Operator-Key: $OPERATOR_KEY" -H 'Content-Type: application/json' \
  -d '{"code": "1002", "reason": "Phishing page, report 4711"}'
```

```
HTTP/1.1 200
Content-Type: application/json

{
  "code": "1002",
  "keyName": "dev",
  "status": "blocked",
  "linkBlocked": true,
  "keyBlocked": false,
  "records": [
    {
      "action": "block",
      "operator": "dev-operator",
      "reason": "Phishing page, report 4711",
      "recordedAt": "2030-02-01T14:05:00.123456Z",
      "changed": true
    }
  ]
}
```

A 200 confirms the block: it is recorded and in force on every instance that runs 1.2. Only a redirect that
was already in progress can still succeed. The look-up and unblock operations return the same fields:

| Field | Meaning |
|---|---|
| `keyName` | The API key that owns the link |
| `status` | What the owner sees. A deleted link shows `deleted` even if it is blocked too |
| `linkBlocked`, `keyBlocked` | Whether the link itself has a block, and whether its key has one. Either stops the link, and each is removed separately |
| `records` | Every block and unblock of this link, newest first. Those of its key are only shown when you look up the key |
| `changed` | `false` if the action changed nothing, because the target was already blocked or not blocked |

Repeating an action is harmless: it succeeds and adds a record with `changed` set to `false`.

**Block an API key:**

```sh
curl -i localhost:8080/api/v1/operator/keys/block \
  -H "X-Operator-Key: $OPERATOR_KEY" -H 'Content-Type: application/json' \
  -d '{"name": "dev", "reason": "Used for phishing, report 4712"}'
```

```
HTTP/1.1 200
Content-Type: application/json

{
  "name": "dev",
  "blocked": true,
  "records": [
    {
      "action": "block",
      "operator": "dev-operator",
      "reason": "Used for phishing, report 4712",
      "recordedAt": "2030-02-01T14:10:00.123456Z",
      "changed": true
    }
  ]
}
```

To undo the examples, send the same bodies to `links/unblock` and `keys/unblock`, with a new reason.
Unblocking a key can take up to `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT`, so give your client a longer timeout.

**Errors.** Without a valid operator key, every request gets 401, whether or not the link or key exists. An
unknown code gives 404 `link-not-found`, and an unknown name 404 `key-not-found`. A missing reason gives 400.
None of these changes or records anything:

```sh
curl -i localhost:8080/api/v1/operator/links/block \
  -H "X-Operator-Key: $OPERATOR_KEY" -H 'Content-Type: application/json' -d '{"code": "1002"}'
```

```
HTTP/1.1 400
Content-Type: application/problem+json

{
  "type": "urn:shortener:problem:validation-error",
  "title": "Validation failed",
  "status": 400,
  "detail": "One or more values are invalid.",
  "instance": "/api/v1/operator/links/block",
  "errors": [
    {"field": "reason", "message": "is required"}
  ]
}
```

A 503 means that the action is **not confirmed**, although in rare cases it took effect. Look the target up,
or repeat the action.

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
