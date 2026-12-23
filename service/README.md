# URL shortener

An HTTP API that turns long URLs into short codes, redirects visitors and reports click
analytics. It uses Java 25, Spring Boot 4 and PostgreSQL 17.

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

# Create one that expires after 30 days without a visit.
curl -i localhost:8080/api/v1/links -H "X-API-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{"url": "https://example.com/guide#install", "idleExpiryDays": 30}'

curl -i localhost:8080/spring-sale                                          # 302
curl -i localhost:8080/api/v1/links/spring-sale -H "X-API-Key: $KEY"        # details
curl -i localhost:8080/api/v1/links/spring-sale/stats -H "X-API-Key: $KEY"  # last 30 days, about 1 s later
curl -i "localhost:8080/api/v1/links/spring-sale/stats?from=2030-01-01&to=2030-01-31" -H "X-API-Key: $KEY"
curl -i -X DELETE localhost:8080/api/v1/links/spring-sale -H "X-API-Key: $KEY"
curl -i localhost:8080/spring-sale                                          # 410
```

The next examples block that first link as an operator, with the operator key from `compose.yaml`:

```sh
OPERATOR_KEY=local-development-only-operator-key-0123456789
operate() { curl -i "localhost:8080/api/v1/operator/$1" -H "X-Operator-Key: $OPERATOR_KEY" "${@:2}"; }
action() { operate "$1" -H 'Content-Type: application/json' -d "$2"; }

operate 'links?code=1000'                                                   # its owner's key name, blocks and records
action links/block '{"code": "1000", "reason": "Phishing page, report 4711"}'
curl -i localhost:8080/1000                                                 # 410
action links/unblock '{"code": "1000", "reason": "Report 4711 was a mistake"}'
curl -i localhost:8080/1000                                                 # 302

action keys/block '{"name": "dev", "reason": "Key leaked"}'                 # everything the key creates
curl -i localhost:8080/1000                                                 # 410
action keys/unblock '{"name": "dev", "reason": "Key replaced"}'
```

Also available: `/v3/api-docs`, `/actuator/health` (with `/liveness` and `/readiness`) and
`/actuator/prometheus`. Restrict the last one to the internal network when you deploy.

## Links

**Duplicates.** Creating a link without an alias for a URL that the same API key already shortened
returns the existing link with 200. The fragment counts: `/guide#install`, `/guide#usage`, `/guide#`
and `/guide` are four different links. The existing link keeps its own expiry settings, whatever the
new request asks for.

**Idle expiry.** A link created with `idleExpiryDays` (1 to 365) expires when it has not been visited
for that many periods of 24 hours. If it also has a fixed expiry, the earlier one counts.

- Every `GET` that is answered with 302 is a visit and restarts the period, even if its click is not
  recorded. `HEAD` requests and reading the details are not visits.
- The details show `idleExpiresAt`, the time at which the link expires if it is not visited again.
- The link still works for a grace period after that, 10 minutes by default, because visits are stored
  in the background. A visit in the last few seconds of the grace period may not count.
- An expired link stays expired.

**Blocked links.** An operator can block a link that you own, or everything your API key has created or
creates later. The short URL then returns the same 410 as an expired or deleted link, and the link's
details show the `status` value `blocked`, which is new in 1.2. A client that only knows `active`,
`expired` and `deleted` must be ready for it.

- You can still read a blocked link's details and statistics, and delete it.
- Creating a link for the same URL again returns the blocked link with 200.
- A blocked API key still works, but its new links are blocked from the start. The create response does
  not show this; the details do.
- Once the last block is removed, the link redirects again, unless it was deleted, its `expiresAt` has
  passed or it had already expired when it was blocked. Its idle period starts again in full.

**Codes that cannot exist** get 404. A path that the service rejects as unsafe before it looks at the
code, such as one with an encoded slash (`/a%2Fb`), gets 400 (`malformed-request`).

## Test it

```sh
mvn verify        # needs Docker, for Testcontainers
mvn test -Pload   # latency at the required rates, over one million links and clicks
```

`OpenApiExportTest` writes the generated API document to `target/openapi.json`.

## Configure it

The service does not start unless these environment variables are set:

| Variable | Meaning |
|---|---|
| `SHORTENER_PUBLIC_BASE_URL` | Base of every short URL, such as `https://sho.rt` |
| `SHORTENER_DB_URL`, `SHORTENER_DB_USERNAME`, `SHORTENER_DB_PASSWORD` | PostgreSQL (JDBC URL) |
| `SHORTENER_VISITOR_HASH_SALT` | At least 32 random characters. Keys the visitor hash, so changing it makes returning visitors look new |

`SHORTENER_API_KEYS` holds comma-separated `name:key` entries. Generate keys randomly, for
example with `openssl rand -hex 32`; they need at least 32 characters. Changes apply at restart:

- A new key under an existing name replaces the old key and keeps its links.
- A name that is no longer listed is revoked.
- An empty list changes nothing, so rotate the last key rather than removing it.

`SHORTENER_OPERATOR_KEYS` holds the keys that may block and unblock, in the same `name:key` format and
with the same rules. Give each operator their own, because its name is stored with every action.
Changes apply at restart. A key that is no longer listed stops working and, unlike above, an empty list
withdraws them all: the service then runs as usual, but nobody can block or unblock. The service does
not start if an operator key is also an API key.

`SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` limits how long unblocking an API key may take, `60s` by default.
On a laptop, a key with one million idle links took between 59 and 121 seconds, so raise the limit for keys that
large, and unblock them at a quiet time.

Behind a proxy, set `SHORTENER_TRUSTED_PROXIES` to its addresses or CIDR ranges. Otherwise all
visitors share the proxy's rate limit.

`SHORTENER_IDLE_EXPIRY_GRACE_PERIOD` sets the grace period of idle expiry, from `1m` to `30d`. The
default is `10m`. Use the same value on every instance, and keep it longer than the database outages
that links in use should survive. Raising it can bring back links that expired within the added time.

`src/main/resources/application.yaml` lists the other
settings and their defaults.

## Blocking links and API keys

Operators use `/api/v1/operator` with their key in `X-Operator-Key`. Restrict that path to the internal
network at the proxy, because it has no rate limit.

- **A 200 confirms the action:** it is recorded, and in force on every instance that runs 1.2. After a
  503, look the target up or repeat the action. Repeating it is harmless.
- **A block covers a link or an API key, not a site.** After a link block, the same key can shorten the
  URL again with an alias, and any other key can shorten it too. Look at the owning key's name, and
  block the key if it is the problem. Revoking a key does not stop its links.
- **Every action needs a reason** of 1 to 500 characters. Reasons are kept forever, so leave out
  personal data. The log lines `link.block`, `link.unblock`, `key.block` and `key.unblock` leave them out.
- **Unblocking a key** restarts the idle period of its links, so it can take a while for a key with very
  many. If it exceeds the limit, the answer is 503 and everything stays blocked. Do not restart
  instances meanwhile, because a starting instance waits for the same key and can fail.
- **Version 1.1 ignores blocks.** Do not rely on a block until every instance runs 1.2. After a rollback
  to 1.1, blocked links redirect again unless they are stopped first.
- **Upgrading from 1.1:** migration V7 blocks nothing. Like V6, it gives up after 2 seconds if long
  queries keep the `links` or `api_keys` table busy, and the service can then be started again.

## Visits to links with idle expiry

A redirect notes the visit in memory and never waits for the database. A separate thread stores the
latest visit of each link every second, and keeps trying for as long as that fails.

- **Outages:** a link in use can expire early only if visits cannot be stored for about as long as the
  grace period. Alert when `shortener_visits_oldest_age_seconds` approaches it. The other metrics are
  `shortener_visits_waiting`, `shortener_visits_stored_total` and `shortener_visits_rejected_total`
  (visits that came too late to count, or whose link was blocked meanwhile).
- **Crash:** loses the visits that were not stored yet, normally about a second's worth.
- **Shutdown:** visits are stored at the same time as the queued clicks, within the same limit.
- **Upgrading from 1.0:** migration V6 gives up after 2 seconds if long queries keep the `links` table
  busy. The service then does not start, nothing has changed, and it can be started again. Use
  `idleExpiryDays` only once every instance runs 1.1, because 1.0 does not store visits.

## Click analytics

A redirect puts its click on an in-memory queue and never waits for the database. One background
thread writes the queue in batches, every second or as soon as 500 clicks are waiting.

- **Privacy:** only the link, the time, the referrer's host and a salted hash of IP and user agent
  are queued and stored. Raw IP addresses, user agents and full referrers never are.
- **Loss:** a full queue, or a batch that fails three times, drops clicks and counts them in
  `shortener_clicks_dropped_total{reason}`. Alert on it, and on `shortener_click_queue_depth`.
  A crash loses the queue without counting it. Do not bill from these figures.
- **Shutdown:** once the web server has stopped, the queue is drained for up to 30 seconds. Give
  the container at least 75 seconds to stop, as `compose.yaml` does.
