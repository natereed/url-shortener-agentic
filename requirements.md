# Requirements: URL shortener service

## Overview

The service is an HTTP API that turns long URLs into short codes, redirects visitors, and reports click analytics for each link. It must be secure by default, observable, tested against a real PostgreSQL database, and runnable locally with one command.

**Terms**

- **Owner:** the API key that created a link.
- **Counter code:** a code generated from the database sequence, as opposed to a custom alias.
- **Active link:** a link that is neither deleted nor expired. A link is expired once the current time reaches its `expiresAt`.
- **Normalized URL:** the submitted URL after FR-16 is applied.

Values marked *(assumed)* are not in the request. They are explained under Assumptions or Open questions.

## Functional requirements

### Creating links

- FR-1: `POST /api/v1/links` with a valid `url` creates a link and returns 201 with `code`, `shortUrl`, `url`, `createdAt` and `expiresAt`. `expiresAt` is `null` if the link never expires.
- FR-2: `shortUrl` is the configured public base URL followed by `/` and the code. It is never built from the request's `Host` header *(assumed)*.
- FR-3: A create request with an `alias` that is valid and unused uses that alias, exactly as given, as the link's code.
- FR-4: An alias that does not match `[A-Za-z0-9_-]{3,32}` is rejected with 400.
- FR-5: An alias that equals a reserved word, ignoring case, is rejected with 400. The reserved words are at least `api`, `actuator`, `health`, `metrics`, `docs`, `swagger-ui`, `v3`, `static`, `admin` and `login`.
- FR-6: An alias that is already used as a code by any link, including an expired or deleted one, is rejected with 409 *(status assumed)*. If concurrent requests ask for the same alias, exactly one succeeds.
- FR-7: A create request with a future `expiresAt` stores that expiry and returns it.
- FR-8: An `expiresAt` that is malformed, lacks a UTC offset, or is not in the future is rejected with 400 *(assumed)*.
- FR-9: A link created without `expiresAt` gets the configured default expiry. If no default is configured, it never expires.
- FR-10: When a request has no alias, and the same API key already has an active link without an alias for the same normalized URL, the service returns that link with 200 and creates nothing. This also holds for concurrent requests: they produce one link.
- FR-11: The duplicate check in FR-10 never matches another key's link, a link with a custom alias, or an expired or deleted link. In those cases a new link is created with 201.

### URL validation and normalization

- FR-12: A `url` that is missing, malformed, has no host, or uses a scheme other than `http` or `https` is rejected with 400.
- FR-13: A `url` longer than 2,048 characters is rejected with 400. One of exactly 2,048 characters is accepted.
- FR-14: A `url` containing user information (`user:pass@host` or `user@host`) is rejected with 400.
- FR-15: A `url` whose host is the service's own public host is rejected with 400, ignoring case and port *(ignoring port assumed)*.
- FR-16: For duplicate comparison, the service lower-cases the scheme and host, removes a default port (80 for `http`, 443 for `https`) and removes the fragment. It leaves the path and query unchanged.

### Idempotent retries

- FR-17: If a create request is repeated with the same API key, `Idempotency-Key` and body within the retention period (24 hours, *assumed*), the service returns the original status and body and creates nothing.
- FR-18: Reusing an `Idempotency-Key` with the same API key but a different body is rejected with 422 *(status assumed)*.
- FR-19: Concurrent create requests with the same API key, `Idempotency-Key` and body create at most one link. A request that arrives while the first is in progress either receives the first one's result or gets 409 *(assumed)*.
- FR-20: Idempotency keys are scoped to the API key, so two API keys using the same value do not affect each other.

### Short codes

- FR-21: A link created without an alias gets a code that is the base62 encoding of the next value of a PostgreSQL sequence, using digits in the order `0-9`, `A-Z`, `a-z`.
- FR-22: The sequence starts at 238,328 (62^3), so the first counter code is `1000` and every counter code has at least four characters.
- FR-23: If an encoded counter value is already taken by an alias, the service takes the next value and the create request still succeeds.
- FR-24: If an encoded counter value equals a reserved word, ignoring case, the service skips it and takes the next value *(assumed; the counter would otherwise eventually produce codes such as `docs`)*.
- FR-25: Codes are case-sensitive: `AbCd` and `abcd` are different links *(assumed for aliases; inherent to base62 for counter codes)*.

### Redirects

- FR-26: `GET /{code}` for an active link returns 302 with the link's long URL in the `Location` header. No API key is needed.
- FR-27: `GET /{code}` for a code that does not exist returns 404.
- FR-28: `GET /{code}` for an expired link returns 410.
- FR-29: `GET /{code}` for a deleted link returns 410.
- FR-30: Redirect responses carry `Cache-Control: no-store`, so later clicks are counted and deletion or expiry takes effect immediately *(assumed)*.

### Link details and deletion

- FR-31: `GET /api/v1/links/{code}` returns 200 to the owner with at least `code`, `shortUrl`, `url`, `createdAt` and `expiresAt`.
- FR-32: The owner can still read the details of an expired or deleted link. The response shows whether the link is active, expired or deleted *(assumed)*.
- FR-33: `DELETE /api/v1/links/{code}` by the owner soft-deletes the link and returns 204.
- FR-34: Deleting a link that is already deleted returns 204 and keeps the original deletion time *(assumed)*.
- FR-35: The details, deletion and statistics endpoints return 404 when the code does not exist.
- FR-36: The same endpoints return 404, not 403, when the link belongs to another key. Apart from request-specific values such as the request id and path, the response is identical to the one for a code that does not exist.

### Recording clicks

- FR-37: Each 302 redirect puts one click event on a bounded in-memory queue. Responses of 404, 410 and 429 record no click *(exclusions assumed)*.
- FR-38: A background writer inserts queued clicks into PostgreSQL in batches.
- FR-39: If the queue is full, the click is dropped, a dropped-click metric is incremented, and the visitor still receives the 302.
- FR-40: A stored click has its link, its time, the referrer's host (if any) and a visitor hash. Only the referrer's host is stored, never its path or query.
- FR-41: The visitor hash is a salted hash of the client IP and user agent, using a salt read from configuration.

### Statistics

- FR-42: `GET /api/v1/links/{code}/stats` returns 200 to the owner with total clicks, clicks per day, top referrers and unique visitors for the period.
- FR-43: `from` and `to` are ISO 8601 dates (`YYYY-MM-DD`) in UTC, both inclusive, and limit every figure in the response *(format assumed)*.
- FR-44: Without `from` and `to`, the period is the last 30 days: today and the 29 days before it, in UTC. If only `to` is given, the period is the 30 days ending on `to`. If only `from` is given, it runs from `from` to today *(details assumed)*.
- FR-45: A malformed date, a `from` later than `to`, or a period longer than 366 days is rejected with 400 *(assumed)*.
- FR-46: Clicks per day has one entry for every day in the period, including days with zero clicks *(assumed)*.
- FR-47: Top referrers lists up to 10 referrer hosts with their click counts, highest first. Clicks without a referrer are reported as a separate direct entry *(assumed)*.
- FR-48: Unique visitors is the number of distinct visitor hashes over the whole period, not the sum of daily counts.
- FR-49: Statistics remain available to the owner after a link expires or is deleted.

### Authentication and rate limits

- FR-50: Every `/api/v1` endpoint requires a valid API key, sent in the `X-API-Key` header *(header assumed)*. A missing or invalid key gets 401, whether or not the requested code exists.
- FR-51: API keys can be provisioned through configuration or, for local use, a Flyway seed.
- FR-52: An API key that exceeds its management API limit gets 429 with a `Retry-After` header. Other keys are unaffected.
- FR-53: A client IP that exceeds the redirect limit gets 429 with a `Retry-After` header. Requests that end in 404 or 410 also count towards the limit *(assumed)*.

### Errors and API documentation

- FR-54: Every error response uses RFC 9457 problem details with content type `application/problem+json`. This includes 401, 404, 405, 415, 429 and 5xx responses.
- FR-55: A validation error identifies the invalid field or parameter *(assumed)*.
- FR-56: The service publishes a generated OpenAPI document that covers every operation in the agreed contract, including its error responses.

## Non-functional requirements

### Security

- NFR-1: API keys are stored only as hashes. Plaintext keys never appear in the database, logs, metrics or error responses.
- NFR-2: The repository contains no secrets. Database credentials, the visitor-hash salt and API keys are read from environment variables. Only `compose.yaml` and local-only seed data may contain development values, clearly labelled as such.
- NFR-3: The service refuses to start if a required secret, including the visitor-hash salt, is missing. It never falls back to a built-in value *(assumed)*.
- NFR-4: Error responses never contain stack traces, SQL or internal class names.
- NFR-5: URLs containing control characters, including encoded line breaks in the host, are rejected, so a stored URL cannot inject response headers.
- NFR-6: Forwarded client-IP headers are ignored unless the request comes from a configured trusted proxy, so clients cannot evade redirect limits by forging them *(assumed)*.
- NFR-7: Of the Actuator endpoints, only health (with liveness and readiness) and Prometheus metrics are exposed. Health responses show no internal details to anonymous callers *(assumed)*.
- NFR-8: Local development keys are not provisioned outside the local configuration *(assumed)*.

### Privacy

- NFR-9: Raw client IP addresses are never written to the database, logs or metrics. They may be held in memory only to compute the visitor hash and enforce rate limits.
- NFR-10: Full referrer URLs and raw user agents are never written to the database or logs *(extension to user agents and logs assumed)*.
- NFR-11: Logs do not contain the query strings of long URLs, which may hold tokens or personal data *(assumed)*.

### Reliability

- NFR-12: A redirect never waits for a click to be stored. Redirects for active links still return 302 when click inserts are slow or failing.
- NFR-13: On graceful shutdown, the service stops accepting requests and drains the click queue before exiting, within a configurable limit (default 30 seconds, *assumed*). Clicks still unwritten at the limit are counted as dropped and logged.
- NFR-14: If a click batch fails to insert, the writer retries a limited number of times, then counts the batch as dropped and carries on *(assumed)*.
- NFR-15: Readiness fails while the database is unreachable and recovers without a restart when it returns. Liveness stays healthy throughout.
- NFR-16: If the database is unavailable, requests that need it fail with 503 within the configured timeouts instead of hanging *(status assumed)*.
- NFR-17: Connection-pool size and the connection, query and request timeouts are set explicitly in configuration.
- NFR-18: Expired and deleted links, and their clicks, stay in the database.
- NFR-19: Several instances can share one database without issuing the same code or creating duplicate links under FR-10 and FR-17.

### Performance

- NFR-20: Redirects have a server-side p95 of at most 50 ms and p99 of at most 100 ms, at 500 redirects per second on one instance with a database holding one million links *(targets assumed)*.
- NFR-21: Create and details requests have a server-side p95 of at most 200 ms at 50 requests per second on one instance *(targets assumed)*.
- NFR-22: A statistics request for the default period has a p95 of at most 1 second for a link with one million clicks in that period *(target assumed)*.
- NFR-23: In normal operation, a click appears in statistics within 5 seconds of its redirect *(target assumed)*.

### Operability

- NFR-24: Metrics are exposed in Prometheus format. Besides standard HTTP, JVM and connection-pool metrics, they include redirects by outcome, click-queue depth, clicks written, clicks dropped and rate-limit rejections *(metric list assumed, except clicks dropped)*.
- NFR-25: Metrics do not use codes, URLs, API keys or IP addresses as labels *(assumed)*.
- NFR-26: Logs are structured JSON, and every log line written while handling a request carries its request id.
- NFR-27: Each response returns the request id in an `X-Request-Id` header. A caller's own `X-Request-Id` is reused only if it is short and contains safe characters; otherwise a new one is generated *(assumed)*.
- NFR-28: Default expiry, rate limits, queue capacity, batch size, flush interval, public base URL, pool size and timeouts can all be changed through configuration without rebuilding.
- NFR-29: `docker compose up` on a clean checkout starts PostgreSQL and the service, applies migrations, and needs no manual steps before the documented example requests work.

### Verification

- NFR-30: `mvn verify` passes, including the Testcontainers integration tests.
- NFR-31: Every functional requirement and every threat mitigation is covered by at least one test that names its id.
- NFR-32: An automated test checks that the generated OpenAPI document covers every operation in the agreed contract.

## Constraints

- **Stack:** Java 25, Spring Boot 4.x, Maven and PostgreSQL 17.
- **Schema:** Flyway migrations manage the schema. Hibernate must not create or alter it (`ddl-auto` is `validate` or `none`).
- **Local run:** `docker compose up` starts PostgreSQL and the service.
- **Tests:** JUnit 5. Integration tests use Testcontainers with a real PostgreSQL, not H2 or another in-memory stand-in.
- **API documentation:** the OpenAPI document is published with springdoc.
- **Operations:** health, liveness and readiness come from Spring Boot Actuator, metrics use the Prometheus format, and logs are structured JSON with a request id.
- **Errors:** RFC 9457 problem details for every error response.
- **API:** management endpoints are JSON under `/api/v1`. The contract may add fields, headers or error responses to the five requested operations, but not change their stated behaviour.
- **Redirect status:** 302, not 301, because browsers cache a 301 indefinitely. That would hide later clicks and keep deleted or expired links working for past visitors.
- **Code generation:** base62 encoding of a PostgreSQL sequence starting at 62^3. Aliases and counter codes share one unique column.
- **Click pipeline:** a bounded in-memory queue with a batching background writer. Clicks are dropped when the queue is full.
- **Rate limits:** held in memory, per instance. With several instances, the effective limit is therefore higher than the configured one, and a restart resets it.
- **Known issue, not to be fixed now:** the sequence lives in one database, so it is a single point of failure and a write bottleneck once the service runs in several regions. The architecture must explain this and the options for a global counter: leasing blocks of ids to each instance, a coordination service, or ids built from region bits plus a local counter.

## Assumptions

- **Links are public.** Counter codes are sequential, so anyone can step through them and find every link's destination. Users must not rely on a short link to keep a URL secret. If links later need to be private, the options are a reversible scramble of the counter before encoding, or longer random codes for private links.
- **Codes are never reused.** An alias stays taken after its link expires or is deleted, because the old code must keep returning 410.
- **The redirect uses the URL as submitted.** Normalization is only for comparison, so `Location` and the `url` field keep the submitted URL, including any fragment.
- **URLs are already encoded.** Non-ASCII characters must arrive percent-encoded, or as punycode in the host. Other URLs are treated as malformed and rejected with 400.
- **The service never fetches destination URLs.** Private or internal hosts are therefore accepted, and reachability is not checked.
- **Validation errors use 400.** The exception is 422 for a reused `Idempotency-Key` with a different body.
- **Idempotency is checked first.** A retry with a known `Idempotency-Key` replays the original response before the duplicate check in FR-10, even if the link has since expired or been deleted.
- **An explicit `null` counts as absent** for `alias` and `expiresAt`.
- **Times are UTC.** Response timestamps use ISO 8601 in UTC, and days in statistics are UTC days.
- **Automated traffic counts as clicks.** Bots and link previews are not filtered. `HEAD` requests get the same status and headers as `GET` but record no click.
- **Unique visitors is an estimate.** People sharing an IP and user agent count as one, and one person on two networks counts as two. Changing the salt makes returning visitors look new.
- **Some click loss is acceptable.** A crash loses the clicks still in memory, and those losses may not appear in the dropped-click metric.
- **Default click-pipeline settings:** a queue of 10,000 events, flushed every second or at 500 events, whichever comes first.
- **TLS is terminated in front of the service** by a proxy or load balancer in deployed environments. Local use is plain HTTP.

## Open questions

Each question has a working assumption, so none blocks design or implementation.

1. **What should happen when a duplicate request has a different `expiresAt`?** Assumed: the existing link is returned with 200 and its expiry is unchanged, as the request's duplicate rule implies. The caller can see the actual expiry in the response.
2. **Should URLs that differ only in their fragment share a link?** Assumed: yes, as the normalization rule requires. A second request for `page#b` therefore returns the link to `page#a`, which may surprise users of single-page applications.
3. **What are the rate limits?** Assumed: 100 requests per minute per API key and 300 redirects per minute per client IP. Large offices or mobile networks sharing one IP may need a higher redirect limit.
4. **What traffic and latency should the service support?** Assumed: the targets in NFR-20 to NFR-23.
5. **How long should click data be kept?** Assumed: indefinitely, with no automatic deletion. Visitor hashes may still count as personal data under some privacy laws, so this needs a privacy review.
6. **Should the visitor-hash salt be rotated?** Assumed: no scheduled rotation, so unique visitors can be counted over long periods. Rotation would improve privacy but inflate counts for periods that span a change.
7. **Should owners be able to read deleted links?** Assumed: yes, with their status shown, because they are kept for statistics and audit.
8. **How long should idempotency keys be remembered?** Assumed: 24 hours, after which the same key is treated as new.
9. **Who may reach the metrics and OpenAPI endpoints?** Assumed: both are available without an API key, and deployed environments restrict metrics to the internal network.
10. **Should repeated failed authentication be throttled?** Assumed: not in this version, because the requested management limit is per API key. Keys must be long and random enough to make guessing impractical.

## Out of scope

- A global counter for multi-region operation.
- Refreshing a link's expiry when it is used (idle expiry).
- Durable click delivery, such as an outbox, instead of the in-memory queue.
- A web UI, user accounts and key management, including a key-management API.
- Custom domains, QR codes and malicious-URL detection.
- Private links, including scrambled or random codes.
- Rate limits shared across instances.
- Operations beyond the five requested, such as listing or editing links or restoring deleted ones.