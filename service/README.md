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

Behind a proxy, set `SHORTENER_TRUSTED_PROXIES` to its addresses or CIDR ranges. Otherwise all
visitors share the proxy's rate limit.

`SHORTENER_IDLE_EXPIRY_GRACE_PERIOD` sets the grace period of idle expiry, from `1m` to `30d`. The
default is `10m`. Use the same value on every instance, and keep it longer than the database outages
that links in use should survive. Raising it can bring back links that expired within the added time.

`src/main/resources/application.yaml` lists the other
settings and their defaults.

## Visits to links with idle expiry

A redirect notes the visit in memory and never waits for the database. A separate thread stores the
latest visit of each link every second, and keeps trying for as long as that fails.

- **Outages:** a link in use can expire early only if visits cannot be stored for about as long as the
  grace period. Alert when `shortener_visits_oldest_age_seconds` approaches it. The other metrics are
  `shortener_visits_waiting`, `shortener_visits_stored_total` and `shortener_visits_rejected_total`
  (visits that came too late to count).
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
