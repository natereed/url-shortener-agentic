# Architecture: URL shortener service

The service is one stateless Spring Boot application backed by one PostgreSQL 17 database. All durable state is in PostgreSQL. Each instance holds only rate-limit buckets and unwritten clicks in memory, so several instances can share a database (NFR-19).

```
                 +-------------------- instance ---------------------+
client --HTTP--> | request id -> rate limit / API key -> controllers |
                 |                      |                |           |
                 |               links, codes       click queue      |
                 |                      |                |           |
                 |                      |          batch writer      |
                 +----------------------|----------------|-----------+
                                        v                v
                                       PostgreSQL 17
```

## Components

The build is a single Maven module producing one executable jar. A multi-module build would add overhead without a second deployable to justify it. Boundaries are packages under `com.example.shortener`.

| Package | Responsibility | Main types | Requirements |
|---|---|---|---|
| `api` | Management controllers, request and response records, problem details, request ids, body-size limit, OpenAPI metadata | `LinkController`, `StatsController`, `ProblemHandler`, `RequestIdFilter`, `BodyLimitFilter` | FR-1, FR-31 to FR-36, FR-54 to FR-56, NFR-4, NFR-26, NFR-27 |
| `codes` | Base62 encoding, sequence access, reserved words, alias rules | `Base62`, `CodeSequence`, `ReservedWords`, `AliasPolicy` | FR-4, FR-5, FR-21 to FR-25 |
| `links` | Link lifecycle, URL validation and normalization, duplicate check, idempotency, persistence | `LinkService`, `UrlPolicy`, `LinkRepository`, `IdempotencyRepository`, `IdempotencyCleaner` | FR-1 to FR-20, FR-31 to FR-36, NFR-5, NFR-18 |
| `redirects` | Public `GET /{code}`, outcome metrics, and the `ClickRecorder` interface | `RedirectController`, `ClickRecorder` | FR-26 to FR-30, FR-37, NFR-12 |
| `analytics` | Click capture, visitor hashing, queue, batch writer, statistics queries | `QueueingClickRecorder`, `VisitorHasher`, `ClickWriter`, `StatsService`, `StatsRepository` | FR-37 to FR-49, NFR-12 to NFR-14, NFR-22, NFR-23 |
| `security` | API-key authentication, key provisioning, security filter chains, client-IP resolution | `ApiKeyFilter`, `ApiKeyProvisioner`, `SecurityConfig`, `ClientIpResolver` | FR-50, FR-51, NFR-1, NFR-6 to NFR-9 |
| `ratelimit` | Token buckets per API key and per client IP | `RateLimiter`, `ApiKeyLimitFilter`, `RedirectLimitFilter` | FR-52, FR-53 |
| `config` | Typed, validated configuration, the UTC `Clock`, data source and timeouts | `ShortenerProperties`, `TimeConfig`, `DatabaseConfig` | FR-9, NFR-2, NFR-3, NFR-17, NFR-28 |

**Dependency rules**

- `api` and `redirects` call `links`.
- `links` calls `codes`.
- `analytics` implements `redirects.ClickRecorder` and uses `links` for ownership checks.
- `links` and `codes` never depend on web types or on `analytics`.
- The core stage ships a no-op `ClickRecorder`, which the analytics stage replaces.

### Key component decisions

**Persistence**
- Use Spring's `JdbcClient` and `JdbcTemplate`, not JPA. The design relies on `ON CONFLICT`, `nextval`, advisory locks and batch inserts, all of which are native SQL.
- Hibernate is not on the classpath, so it cannot alter the schema. If it is ever added, `ddl-auto` must be `none` or `validate`.

**API keys**
- `SHORTENER_API_KEYS` holds comma-separated `name:key` entries. `ApiKeyProvisioner` stores a SHA-256 hash of each key at startup, matched by name.
- Changing a key under the same name rotates it and keeps its links. Removing a name revokes that key.
- An empty list logs a warning and changes nothing, so a missing variable cannot revoke every key.
- Keys shorter than 32 characters, or the same key under two names, stop startup.
- A fast hash is acceptable because keys are long and random. A slow password hash would add cost to every request.
- No Flyway seed is used. `compose.yaml` supplies a clearly labelled development key through the same variable (FR-51, NFR-8, NFR-29).

**Security filter chains**
- `/api/v1/**` requires a key and is stateless. CSRF protection is off because no cookies are used.
- Everything else is public, but only the redirect, OpenAPI, health and Prometheus paths are mapped.

**Client IP**
- `ClientIpResolver` uses the socket address unless it belongs to a configured trusted proxy range, which is empty by default.
- Behind a trusted proxy, it reads `X-Forwarded-For` from right to left and takes the first untrusted address.
- Set `server.forward-headers-strategy=none`, because Tomcat's own handling trusts private address ranges by default (NFR-6).

**Errors**
- `ProblemHandler` covers controller errors.
- The security entry point, filters, request firewall, `/error` fallback and a custom Tomcat error valve use the same format. Without them, 401, 429 and malformed-request responses would not meet FR-54.

**Reserved words**
- Add `error` and `webjars` to the FR-5 list, because the framework or Swagger UI may serve those paths.

**Virtual threads**
- Enable them so that requests waiting on a slow database do not exhaust a fixed thread pool. The connection pool limits database concurrency.

### Default configuration

All values can be changed without rebuilding (NFR-28).

| Setting | Default |
|---|---|
| Public base URL, database credentials, visitor-hash salt | None: startup fails if missing (NFR-3) |
| Link expiry | None |
| API-key limit / redirect limit | 100 / 300 per minute |
| Click queue, batch size, flush interval | 10,000, 500, 1 s |
| Shutdown drain limit | 30 s |
| Idempotency retention | 24 h |
| Connection pool size | 20 |
| Wait for a pooled connection | 1 s |
| Database connect / socket timeout | 2 s / 10 s |
| Query timeout (normal / statistics) | 2 s / 5 s |
| Create transaction timeout | 5 s |
| Concurrent statistics requests | 4 |
| Request body limit | 16 KB |

### Observability

- **Logs:** Spring Boot structured JSON, with the request id taken from the logging context. Log codes and destination hosts only, never full URLs (NFR-11). Set the PostgreSQL driver's `logServerErrorDetail=false` so that errors do not include row values.
- **Metrics** (NFR-24, NFR-25):
  - `shortener_redirects_total{outcome}`
  - `shortener_click_queue_depth`
  - `shortener_clicks_written_total`
  - `shortener_clicks_dropped_total{reason}`, where the reason is `queue_full`, `insert_failed` or `shutdown`
  - `shortener_rate_limited_total{limiter}`
- **Health:** readiness includes the database check; liveness does not (NFR-15).

## Data model

Timestamps are `timestamptz`. The application sets them from an injected UTC clock, truncated to microseconds so that the create response matches later reads.

### Migrations

| Migration | Creates | Stage |
|---|---|---|
| `V1__create_api_keys.sql` | `api_keys` | Core |
| `V2__create_links.sql` | `link_code_seq`, `links` and its indexes | Core |
| `V3__create_idempotency_keys.sql` | `idempotency_keys` and its index | Core |
| `V4__create_click_events.sql` | `click_events` and its index | Analytics |

### Code sequence

```sql
CREATE SEQUENCE link_code_seq AS bigint
  START WITH 238328 MINVALUE 238328 INCREMENT BY 1 CACHE 1 NO CYCLE;
```

238,328 is 62^3, so the first code is `1000` (FR-22). Sequence values are not returned on rollback, so gaps are normal.

### `api_keys`

| Column | Type | Constraints |
|---|---|---|
| `id` | `bigint` identity | Primary key |
| `name` | `varchar(100)` | Not null, unique |
| `key_hash` | `bytea` | Not null, unique, 32 bytes |
| `created_at` | `timestamptz` | Not null |
| `revoked_at` | `timestamptz` | Null while the key is valid |

### `links`

| Column | Type | Constraints |
|---|---|---|
| `id` | `bigint` identity | Primary key |
| `code` | `varchar(32) COLLATE "C"` | Not null, unique, matches `^[A-Za-z0-9_-]{3,32}$` |
| `api_key_id` | `bigint` | Not null, foreign key to `api_keys` |
| `url` | `varchar(2048)` | Not null, exactly as submitted |
| `normalized_url_hash` | `bytea` | Not null, SHA-256 of the normalized URL, 32 bytes |
| `custom_alias` | `boolean` | Not null |
| `created_at` | `timestamptz` | Not null |
| `expires_at` | `timestamptz` | Null if the link never expires |
| `deleted_at` | `timestamptz` | Null unless deleted |

- **`links_code_key`**, unique on `code`: serves redirects and guarantees that aliases and counter codes never collide (FR-6, FR-23).
- **`links_dedupe_idx`** on `(api_key_id, normalized_url_hash) WHERE NOT custom_alias AND deleted_at IS NULL`: serves the duplicate check (FR-10).

The duplicate index cannot be unique. An expired link must not block a new one, and an index condition cannot refer to the current time. A lock enforces uniqueness instead, as described under Request flows.

### `idempotency_keys`

| Column | Type | Constraints |
|---|---|---|
| `api_key_id` | `bigint` | Primary key part 1, foreign key to `api_keys` |
| `idempotency_key` | `varchar(255)` | Primary key part 2 |
| `request_hash` | `bytea` | Not null, 32 bytes |
| `response_status` | `smallint` | Not null, 200 or 201 |
| `response_body` | `text` | Not null, exact JSON returned |
| `expires_at` | `timestamptz` | Not null, indexed for cleanup |

An hourly job deletes expired rows. Lookups also ignore them, so correctness does not depend on the job.

### `click_events`

| Column | Type | Constraints |
|---|---|---|
| `id` | `bigint` identity | Primary key |
| `link_id` | `bigint` | Not null, foreign key to `links` |
| `clicked_at` | `timestamptz` | Not null, time of the redirect |
| `referrer_host` | `varchar(255)` | Null for direct clicks |
| `visitor_hash` | `bigint` | Not null |

- **Index:** `click_events_stats_idx` on `(link_id, clicked_at) INCLUDE (referrer_host, visitor_hash)` allows index-only scans for statistics.
- **Vacuum:** lower the table's insert-triggered autovacuum threshold (`autovacuum_vacuum_insert_scale_factor = 0.02`), because index-only scans depend on recent vacuuming.
- **Visitor hash:** the first 64 bits of HMAC-SHA-256 over IP and user agent, keyed with the salt (FR-41). Eight bytes keep distinct counts fast, and collisions are negligible at one million visitors.

Links and clicks are never physically deleted (NFR-18).

## Request flows

Every request first gets a request id, which is returned in `X-Request-Id`.

### Create: `POST /api/v1/links`

1. **Authenticate.** Hash `X-API-Key` and look up a key that is not revoked. Return 401 if there is none (FR-50).
2. **Rate limit.** Take a token for the API key. If none is left, return 429 with `Retry-After` (FR-52).
3. **Parse.** Return 400 for unreadable JSON or an `Idempotency-Key` that is not 1 to 255 printable ASCII characters. Hash the submitted `url`, `alias` and `expiresAt` values as the request fingerprint.
4. **Validate without responding yet.** Check the URL, alias and expiry, and hold any errors until step 6. A valid retry may arrive after its `expiresAt` has passed and must still get the original response.
   - The URL must be at most 2,048 characters, ASCII, free of control characters, and parseable with an `http` or `https` scheme, a host and a valid port.
   - User information, `%` in the host, and the service's own host are rejected. The own-host check ignores case, port and a trailing dot (FR-12 to FR-15, NFR-5).
5. **Begin a transaction** at `READ COMMITTED`. If there is an `Idempotency-Key`:
   - Call `pg_try_advisory_xact_lock` on a hash of the API key id and `Idempotency-Key`. If another request holds the lock, return 409 (FR-19).
   - Look up an unexpired record. If the fingerprint matches, return the stored status and body (FR-17). If it differs, return 422 (FR-18).
6. **Report validation errors** from step 4 as 400, naming the fields (FR-55).
7. **With an alias:** run `INSERT ... ON CONFLICT (code) DO NOTHING`. If no row is inserted, return 409. Concurrent requests wait on the unique index, so exactly one succeeds (FR-6).
8. **Without an alias:**
   1. Take a blocking `pg_advisory_xact_lock` on a hash of the API key id and normalized URL hash.
   2. In a new statement, look for an active counter-code link with that key and hash. If found, the result is that link with 200 (FR-10).
   3. Otherwise take `nextval`, encode it, and skip it if it is reserved (FR-24).
   4. Insert with `ON CONFLICT (code) DO NOTHING`. If an alias already has the code, repeat from step 3 (FR-23).
9. **Store the idempotency record**, if a key was sent, in the same transaction. Replace any expired record.
10. **Commit**, then return 201, or 200 for an existing link.

**Notes**

- **Locking.** Requests always take the idempotency lock before the duplicate lock, and the idempotency lock never waits. This avoids deadlocks. A hash collision between locks can only cause an unnecessary wait or a retryable 409.
- **Alias runs.** The code loop is limited by the transaction timeout, not a small retry count. Someone could register a long run of upcoming codes as aliases. Sequence values survive rollback, so even a timed-out request moves the counter past the run.
- **Failed creates.** Only 200 and 201 responses are stored. A repeated 400 or alias 409 is evaluated again and gives the same status, because past expiries stay past and codes are never released. After a failed create, the client can reuse the key with a corrected body. FR-18 therefore applies to keys that completed a create.

### Redirect: `GET /{code}`

1. **Resolve the client IP** and take a token for it. IPv6 clients are grouped by /64, because one client usually controls the whole block. If no token is left, return 429 with `Retry-After` (FR-53).
2. **Check the code's shape.** If it cannot be a code, return 404 without querying the database.
3. **Read the link** by `code` in one indexed query.
4. **Choose the outcome:** missing gives 404, and deleted or expired gives 410 (FR-27 to FR-29).
5. **Record the click** if the request is `GET`:
   - Extract the referrer's host and compute the visitor hash. The raw IP, user agent and referrer never enter the queue (NFR-9, NFR-10).
   - Call the non-blocking `offer` on the queue. If it is full, count a dropped click (FR-39).
   - An error while recording is logged and never affects the redirect.
6. **Return 302** with the stored URL unchanged in `Location` and `Cache-Control: no-store` (FR-26, FR-30).

In the background, one writer thread collects up to 500 clicks or waits one second, whichever comes first. It then inserts the batch in one transaction (FR-38, NFR-23).

### Stats: `GET /api/v1/links/{code}/stats`

1. **Authenticate and rate limit**, as for create.
2. **Resolve the period.** Apply the FR-44 defaults and return 400 for invalid dates or a period over 366 days (FR-45). This happens before the link lookup, so the response does not reveal whether a code exists.
3. **Take one of four statistics permits**, waiting up to one second. If none is free, return 503 with `Retry-After`. This stops heavy queries from using the connections that redirects need.
4. **Begin a read-only `REPEATABLE READ` transaction**, so that all figures come from the same snapshot. Raise `work_mem` to 64 MB for this transaction.
5. **Find the link** by code and owner. A missing link and another key's link both match no row and give the same 404 (FR-36). Expired and deleted links are allowed (FR-49).
6. **Run three queries** over `clicked_at >= from` and `clicked_at < to + 1 day`, in UTC:
   - clicks per day
   - clicks per referrer host: the top 10, plus the direct count
   - distinct visitor hashes over the whole period (FR-48)
7. **Assemble the response.** Fill missing days with zero and add up the daily counts for the total (FR-46).

### Details and delete

- **Details** reads by code and owner, and derives the status `deleted`, `expired` or `active`, in that order (FR-32).
- **Delete** sets `deleted_at = COALESCE(deleted_at, :now)` for that code and owner. One matched row gives 204, and none gives 404. Repeating it keeps the first deletion time (FR-34).

## Trade-offs

| Decision | Alternatives | Why this choice | Cost accepted |
|---|---|---|---|
| **Counter codes** (FR-21) | Random codes; hash of the URL | Codes are short, and two counter values never collide. Random codes need collision retries and more characters. URL hashes conflict with per-owner links. | Codes can be enumerated and reveal creation volume. Links must be treated as public. The sequence is a central dependency. |
| **302 redirect** (FR-26) | 301; 307 | Browsers may cache a 301 indefinitely, hiding clicks and keeping deleted links alive. 307 offers no benefit for `GET`. | Every visit reaches the service, so redirects must be fast. |
| **In-memory click queue** (FR-37) | Synchronous insert; outbox table; message broker | Redirect latency does not depend on click writes, and there is nothing extra to operate. | A crash loses queued clicks, and a full queue drops them. Unsuitable for billing-grade counts. |
| **In-memory rate limits** (FR-52, FR-53) | Redis; PostgreSQL counters; gateway limits | No network call per request and no extra service. | With N instances, the effective limit can reach N times the configured one. Restarts reset it. |
| **Soft delete** (FR-33) | Hard delete; separate archive table | Old codes keep returning 410, are never reused, and keep their statistics. | Tables only grow, and every active-link query must check `deleted_at`. |
| **Advisory lock for duplicates** (FR-10) | Unique index; serializable transactions | A unique index cannot account for expiry. Serializable transactions need retry handling throughout. | The rule lives in application code, so every creation path must use `LinkService`. |
| **409 for an in-progress retry** (FR-19) | Wait for the first request | Waiting retries would hold database connections. | The client must retry once more. |
| **No redirect cache** | Per-instance cache; Redis | One indexed read should meet NFR-20, and deletion takes effect at once on every instance. | Redirects fail when the database is down. |
| **Statistics from raw clicks** | Daily rollup tables | One source of truth and exact distinct counts for any period. | Cost grows with clicks. NFR-22 must be proven by test. |

If the statistics test misses NFR-22, add a daily rollup for counts and a table of distinct visitors per link and day. The API would not change.

## Failure modes

### The database is slow

- Queries stop at their timeout, and waiting for a connection stops after one second. Both return 503 with `Retry-After` (NFR-16).
- Clicks collect in the queue while redirects that can still read their link return 302 (NFR-12).
- The statistics permits stop reports from using the whole pool.

### The database is down

- Creates, details, statistics and redirects return 503. Authentication also needs the database, so management requests get 503 rather than 401.
- Readiness fails and liveness stays healthy, so the instance leaves the load balancer without being restarted. The pool reconnects when the database returns (NFR-15).
- The writer tries each batch three times with increasing delays, then drops and counts it (NFR-14).
- An instance started during an outage cannot run its migrations, so it exits and relies on the platform to restart it.

### The click queue fills

- New clicks are dropped and counted, and visitors still get their 302 (FR-39).
- At 500 redirects per second, the default queue holds about 20 seconds of clicks.
- Alert on any increase in dropped clicks and on sustained queue depth.

### An instance crashes

- Its queued clicks are lost, up to 10,000 plus the batch being written. They do not appear in the dropped-click metric.
- An unfinished create rolls back and its locks are released. At most, a sequence value is skipped.
- A link and its idempotency record commit together, so a retry on another instance is safe.
- Its rate-limit buckets reset.

### An instance shuts down normally

- The web server stops accepting requests and finishes active ones. The writer then drains the queue for up to 30 seconds, and counts and logs what remains (NFR-13).
- The writer must have a lower Spring lifecycle phase than the web server, so that it stops afterwards.
- Set Spring's per-phase timeout to 35 seconds. The container's stop grace period must cover both phases, so use 75 seconds.

### A client retries a create

| Situation | Result |
|---|---|
| Same `Idempotency-Key`, first request finished | Original status and body (FR-17) |
| Same `Idempotency-Key`, first request still running | 409; retry shortly (FR-19) |
| Same `Idempotency-Key`, different body | 422 (FR-18) |
| No `Idempotency-Key`, no alias | Existing active link with 200 (FR-10) |
| No `Idempotency-Key`, with alias | 409, even if the first attempt succeeded; the client can read the link's details to confirm |

The two 409 cases use different problem `type` values so that clients can tell them apart.

### A click batch has an uncertain result

If the connection drops during commit, the writer cannot tell whether the batch was stored. It retries, so those clicks may occasionally be counted twice. Preventing this would need a unique id on every click, which is not worth the extra index for approximate analytics.

## Scaling

### Within one region

Add instances behind a load balancer. The total of all connection pools must stay below PostgreSQL's connection limit. The likely next steps are read replicas for statistics, a short-lived redirect cache, and time-based partitioning of `click_events`. Replicas and caches would delay the effect of deletion, so FR-30 would need revisiting before using either for redirects.

### Why the single sequence limits multi-region operation

- **Latency:** every create outside the database's region needs a cross-region round trip.
- **Availability:** if that region or its connection fails, no region can create links.
- **Write concentration:** `nextval` itself is cheap, but every associated link insert goes to the same primary.
- **Failover:** with asynchronous replication, a promoted replica may be behind and issue values already used. The sequence must be moved forward before accepting writes.

### Options for a global counter (not built now)

| Option | How it works | Benefits | Costs |
|---|---|---|---|
| **Block leasing** | Each instance reserves a range, such as 10,000 ids, and allocates from it locally. | Few central calls. Creation survives an outage until the block runs out. Small change to `CodeSequence`. | A central allocator remains. Crashes waste part of a block. Codes are no longer in creation order. Needs early refill logic. |
| **Coordination service** | A replicated store such as etcd or ZooKeeper issues ids or, preferably, blocks. | Survives the loss of a region if a quorum remains. Strong uniqueness. | Another critical system to run. Cross-region consensus on each write, which is too slow per id, so blocks are still needed. |
| **Region bits plus a local counter** | Each region has a number and its own sequence. The region is combined with the local value. | No cross-region calls. Regions stay independent. | The maximum number of regions is fixed early. Region numbers must never be duplicated. Codes get longer, and uneven traffic wastes code space. |

**Recommendation:** use a region number with a local counter, placing the region in the low-order part. With 16 slots, each region's sequence uses `INCREMENT BY 16` and a different start above every value already issued. This keeps codes shorter than high-order region bits would. Block leasing suits a single write region that needs to survive short database outages.

### What a global counter does not solve

Aliases need global uniqueness and can collide with counter codes from any region. The duplicate check and idempotency also assume one database, and redirects need link data nearby. A multi-region design must therefore also choose alias ownership, a home region for each API key, and a replication strategy. Changing only the counter is not enough.

## Task breakdown

Tasks are listed in build order. Each includes tests that name the requirement ids it covers (NFR-31).

### Core stage: links, codes, redirects, security, persistence

- T-1: Create the Maven project, typed configuration with startup validation, UTC clock, explicit pool and timeouts, and the Testcontainers base test. Covers NFR-2, NFR-3, NFR-17, NFR-28, NFR-30. No dependencies.
- T-2: Add migrations V1 to V3 and schema tests, including the sequence start value. Covers FR-22, NFR-18; depends on T-1.
- T-3: Add request ids, JSON logging, the body limit, and problem details for controllers, filters, `/error` and Tomcat errors, including the 503 mapping. Covers FR-54, FR-55, NFR-4, NFR-11, NFR-16, NFR-26, NFR-27; depends on T-1.
- T-4: Implement base62, sequence access, reserved words and alias rules. Covers FR-4, FR-5, FR-21, FR-22, FR-24, FR-25; depends on T-2.
- T-5: Implement URL validation, normalization and hashing. Covers FR-12 to FR-16, NFR-5; depends on T-1.
- T-6: Implement key provisioning, authentication and the security filter chains. Covers FR-50, FR-51, NFR-1, NFR-8; depends on T-2, T-3.
- T-7: Implement client-IP resolution and both rate limiters with their metric. Covers FR-52, FR-53, NFR-6, NFR-9, NFR-24; depends on T-3, T-6.
- T-8: Implement link creation with aliases, expiry, counter codes and the duplicate check, including concurrency tests. Covers FR-1 to FR-3, FR-6 to FR-11, FR-23, NFR-19; depends on T-4, T-5, T-6.
- T-9: Add idempotent creation, concurrency tests and the cleanup job. Covers FR-17 to FR-20, NFR-19; depends on T-8.
- T-10: Implement link details and soft delete. Covers FR-31 to FR-36, except the statistics endpoint; depends on T-8.
- T-11: Implement redirects, outcome metrics, and the `ClickRecorder` interface with a no-op version. Covers FR-26 to FR-30, NFR-24, NFR-25; depends on T-7, T-8.
- T-12: Configure health, readiness, liveness and Prometheus, with a database outage and recovery test. Covers NFR-7, NFR-15, NFR-16, NFR-24; depends on T-6, T-11.
- T-13: Publish the OpenAPI document and add the contract coverage test for the core operations. Covers FR-56, NFR-32; depends on T-9, T-10, T-11.
- T-14: Add the Dockerfile, `compose.yaml` and documented example requests. Covers NFR-29; depends on T-12, T-13.
- T-15: Add load tests for redirects with one million links, and for create and details, in a separate Maven profile. Covers NFR-20, NFR-21; depends on T-10, T-11.

### Analytics stage: click capture, stats

- T-16: Add migration V4 with the statistics index and autovacuum setting. Covers FR-40, NFR-18; depends on T-2.
- T-17: Implement visitor hashing and referrer-host extraction. Covers FR-40, FR-41, NFR-9, NFR-10; depends on T-7.
- T-18: Implement the bounded queue and replace the no-op `ClickRecorder`, with queue-depth and dropped-click metrics. Covers FR-37, FR-39, NFR-12, NFR-24; depends on T-11, T-17.
- T-19: Implement the batch writer with retries and graceful drain, including tests with slow and failing inserts. Covers FR-38, NFR-12 to NFR-14, NFR-23, NFR-24; depends on T-16, T-18.
- T-20: Implement period handling, statistics queries, permits and the endpoint. Covers FR-35, FR-36, FR-42 to FR-49; depends on T-10, T-16.
- T-21: Extend the OpenAPI document, contract test and example requests to statistics. Covers FR-56, NFR-29, NFR-32; depends on T-13, T-14, T-20.
- T-22: Test statistics latency with one million clicks, and repeat the redirect load test with click capture enabled. Covers NFR-20, NFR-22, NFR-23; depends on T-15, T-19, T-20.
- T-23: Run the full flow from create to redirect to statistics, and check that every requirement id is named by a test. Covers NFR-30, NFR-31; depends on T-21, T-22.