# Threat model: URL shortener service

## Scope and method

This model applies STRIDE to the design in `architecture.md`. Likelihood and impact are judgements for an internet-facing deployment, assuming the controls in the requirements but no others.

- **Likelihood:** Low (needs unusual access or effort), Medium (feasible for a motivated attacker), High (expected in normal operation).
- **Impact:** Low (nuisance), Medium (one owner affected, or degraded service), High (many owners affected, credentials or personal data exposed, or an outage).
- **Ids:** threats are `TH-n`, because the architecture uses `T-n` for tasks. Mitigations are `M-n`. Each is defined once and must be named by at least one test (NFR-31).
- **Stage:** M-37 to M-41, M-51 and M-52 belong to the analytics stage, as do the statistics parts of M-20, M-21, M-24 and M-34. The rest belong to the core stage.

### Assets

- API keys, database credentials and the visitor-hash salt
- The integrity of links: where a code sends visitors
- Each owner's link details and statistics
- Visitors' personal data: IP address, user agent and referrer
- Availability, especially of redirects

### Trust boundaries

| Boundary | Untrusted input |
|---|---|
| Visitor to `GET /{code}` | Path, `Referer`, `User-Agent`, `X-Forwarded-For`, `Host`, `X-Request-Id` |
| API client to `/api/v1` | All of the above, plus body, query parameters, `X-API-Key` and `Idempotency-Key`. Key holders are authenticated but not trusted with other keys' data. |
| Proxy to service | Forwarded headers, trusted only from configured addresses |
| Service to PostgreSQL | Stored URLs and referrers remain untrusted when read back |
| Operator to service | Environment variables, metrics and logs |

### Summary

| Threat | STRIDE | Likelihood | Impact |
|---|---|---|---|
| TH-1 Malicious redirect targets | Spoofing | High | High |
| TH-2 Redirect loops | Denial of service | Medium | Low |
| TH-3 Response header injection | Tampering | Low | High |
| TH-4 Host header poisoning | Spoofing | Medium | Medium |
| TH-5 SSRF-style URLs | Information disclosure | Medium | Low |
| TH-6 Squatting on reserved words | Spoofing, denial of service | Medium | High |
| TH-7 Squatting on codes | Denial of service, tampering | Medium | Medium |
| TH-8 Enumeration of public codes | Information disclosure | High | Medium |
| TH-9 Access to other keys' links | Information disclosure, tampering | Medium | High |
| TH-10 API key theft from storage | Information disclosure | Low | High |
| TH-11 API key leakage at runtime | Information disclosure | Medium | High |
| TH-12 Key guessing and authentication bypass | Elevation of privilege | Low | High |
| TH-13 Unsafe keys or secrets in deployment | Elevation of privilege | Medium | High |
| TH-14 Rate-limit bypass | Denial of service | High | Medium |
| TH-15 Rate-limiter memory exhaustion | Denial of service | Medium | High |
| TH-16 Click flooding | Tampering, denial of service | High | Medium |
| TH-17 Poisoned referrers | Tampering | Medium | Medium |
| TH-18 Expensive or slow requests | Denial of service | Medium | High |
| TH-19 Log injection | Tampering, repudiation | Medium | Medium |
| TH-20 Exposure of raw personal data | Information disclosure | Medium | High |
| TH-21 Reversal of visitor hashes | Information disclosure | Low | High |
| TH-22 Leakage through errors and operational endpoints | Information disclosure | Medium | Medium |
| TH-23 Untraceable actions | Repudiation | Medium | Medium |
| TH-24 SQL injection | Tampering, elevation of privilege | Low | High |

## Threats and mitigations

### Redirects and URLs

#### TH-1: Malicious redirect targets (open redirect)

- **Component:** `UrlPolicy`, `RedirectController`
- **Attack:** An attacker uses the service's trusted domain to disguise a phishing page, a script URL or a misleading URL such as `https://bank.example@evil.example`. Or they try to steer an existing link elsewhere through request parameters.
- **Likelihood:** High. **Impact:** High.
- **Mitigations:**

- M-1: a URL with a scheme other than `http` or `https`, including `javascript:`, `data:`, `file:` and `ftp:`, is rejected with 400.
- M-2: a URL that has no host, contains a backslash or contains a non-ASCII character is rejected with 400.
- M-3: a URL with user information is rejected with 400, for both `user@host` and `user:pass@host`.
- M-4: the `Location` header always equals the stored URL; query parameters, `Host` and `X-Forwarded-Host` on the redirect request do not change it.

Redirecting to arbitrary sites is the product's purpose, so phishing remains possible. See R-1.

#### TH-2: Redirect loops

- **Component:** `UrlPolicy`
- **Attack:** A link points to the service itself, directly or under a variant spelling of its host. Visitors loop until the browser gives up, and every hop costs a query and a click record.
- **Likelihood:** Medium. **Impact:** Low.
- **Mitigations:**

- M-5: a URL whose host is the service's public host is rejected with 400, including variants in upper case, with a different port or with a trailing dot.

M-31 limits the load from a loop. Loops through a third party cannot be detected at creation. See R-2.

#### TH-3: Response header injection

- **Component:** `UrlPolicy`, `RedirectController`
- **Attack:** A URL contains line breaks, raw or encoded in the host, so that the `Location` header splits and adds attacker-controlled headers.
- **Likelihood:** Low. **Impact:** High.
- **Mitigations:**

- M-6: a URL containing a raw control character (such as CR, LF, NUL or tab), or any `%` in its host, is rejected with 400.
- M-7: a URL with `%0d%0a` in its path or query is redirected with those characters still encoded, and the response contains no additional header.

#### TH-4: Host header poisoning

- **Component:** `LinkController`
- **Attack:** A forged `Host` or `X-Forwarded-Host` makes the API return a `shortUrl` on the attacker's domain, which the client then distributes.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-8: `shortUrl` uses the configured public base URL when the create request carries a different `Host` or `X-Forwarded-Host`.

#### TH-5: SSRF-style URLs

- **Component:** `UrlPolicy`, `LinkService`, `ClientIpResolver`
- **Attack:** An attacker submits `http://169.254.169.254/`, `http://localhost:5432/` or an internal host name, hoping the service will fetch or resolve it and expose internal systems.
- **Likelihood:** Medium. **Impact:** Low, because the service never fetches destinations.
- **Mitigations:**

- M-9: creating, reading and following a link to a local test listener opens no connection from the service to that listener.
- M-10: a URL with an unresolvable or private host is accepted with 201, showing that validation depends on neither DNS nor reachability.

Private hosts are accepted by design. Any future preview, scanning or reachability feature would need its own SSRF controls. See R-3.

### Codes and aliases

#### TH-6: Squatting on reserved words

- **Component:** `ReservedWords`, `AliasPolicy`, `CodeSequence`
- **Attack:** Someone registers `login`, `admin` or `docs` to impersonate a service page, or to shadow a current or future route. The counter could also reach such a word by itself.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-11: an alias equal to any reserved word, including `error` and `webjars`, is rejected with 400 in lower, upper and mixed case.
- M-12: the first path segment of every route the application maps, other than `/{code}`, is either a reserved word or not a valid alias.
- M-13: when the next counter value encodes to a reserved word, ignoring case, the create request succeeds with a later code.

#### TH-7: Squatting on codes

- **Component:** `LinkService`, `CodeSequence`
- **Attack:** A key holder registers upcoming counter codes as aliases so that other owners' creates fail. Or they claim an alias after its link is deleted or expires, and so inherit its visitors.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-14: with the next 100 counter codes already registered as aliases, a create request without an alias still returns 201 with an unused code.
- M-15: an alias used by an active, expired or deleted link, whichever key owns it, is rejected with 409, and the existing link is unchanged.

Look-alike aliases and brand names are not blocked. See R-1.

#### TH-8: Enumeration of public codes

- **Component:** `RedirectController`
- **Attack:** Codes are sequential, so a script walks through them, collects every destination and estimates how many links are created.
- **Likelihood:** High. **Impact:** Medium, because long URLs may contain tokens or personal data.
- **Mitigations:**

- M-16: requests ending in 404 or 410, including those for malformed codes, use up the redirect limit; once it is reached, the next request gets 429.
- M-17: 404 and 410 redirect responses contain no long URL, owner, creation time, expiry time or deletion time.
- M-18: a 302 redirect response contains no owner name, API key id or click count in its headers or body.

These slow enumeration but do not prevent it. See R-4.

#### TH-9: Access to other keys' links

- **Component:** `LinkController`, `StatsController`, `LinkService`
- **Attack:** One key holder reads, deletes or gathers statistics on another's link. Or they compare status codes and bodies to learn whether a link has another owner.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-19: details and delete requests for another key's link return a 404 identical to that for a missing code, apart from the request id and path.
- M-20: a statistics request for another key's link returns a 404 identical to that for a missing code, apart from the request id and path.
- M-21: invalid statistics dates return the same 400 for the caller's own link, another key's link and a missing code.
- M-22: after another key tries to delete a link, the link still redirects with 302 and its owner still sees it as active.
- M-23: two API keys that submit the same URL, or the same `Idempotency-Key`, each receive their own link and never the other's response.

An alias conflict does reveal that a code exists, but `GET /{code}` already shows that to anyone.

### API keys and authentication

#### TH-10: API key theft from storage

- **Component:** `api_keys`, `ApiKeyProvisioner`
- **Attack:** A database dump, backup or read-only access exposes usable keys.
- **Likelihood:** Low. **Impact:** High.
- **Mitigations:**

- M-24: after provisioning and use of a key, no column of any table contains its plaintext, and `key_hash` holds its 32-byte SHA-256 hash.
- M-25: startup fails if a configured API key has fewer than 32 characters or if two names share one key.

SHA-256 without a salt is acceptable only for random keys. Length does not prove randomness, so operators must generate keys with at least 128 bits of entropy.

#### TH-11: API key leakage at runtime

- **Component:** `ApiKeyFilter`, logging, metrics, `ProblemHandler`
- **Attack:** Keys appear in logs, metrics, error messages or URLs, where people with less access can read them.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-26: after successful, 401, 400 and 429 requests, the submitted key appears in no log line, metric or response body.
- M-27: a valid key sent as a query parameter instead of in `X-API-Key` gets 401.
- M-28: when startup fails because of an invalid API key or salt, the output does not contain the value.

Keys also need TLS between client and proxy, which the deployment provides.

#### TH-12: Key guessing and authentication bypass

- **Component:** `ApiKeyFilter`, `SecurityConfig`
- **Attack:** An attacker guesses keys, uses a revoked one, or varies the path to avoid the authentication filter. A flood of invalid keys also costs a database lookup each time.
- **Likelihood:** Low. **Impact:** High.
- **Mitigations:**

- M-29: every operation under `/api/v1` returns 401 for a missing, unknown or revoked key, whether or not the code exists; no variant with a trailing slash, doubled slash or encoded character returns link data without a key.
- M-30: a key shorter than 32 characters gets 401 without a database query.

Failed authentication is not throttled in this version. See R-5.

#### TH-13: Unsafe keys or secrets in deployment

- **Component:** `ApiKeyProvisioner`, `ShortenerProperties`, `compose.yaml`
- **Attack:** The public development key works in production, a secret is committed, or a compromised key stays valid because its removal had no effect.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-42: the application starts with no usable API key when none is configured, and the development key appears in no packaged configuration or migration.
- M-43: startup fails if the database credentials, visitor-hash salt or public base URL is missing.
- M-44: after a restart with a changed key under the same name, the old key gets 401 and the new key can read the existing links.
- M-45: after a restart with one name removed and at least one remaining, the removed name's key gets 401.

An empty key list changes nothing, so the last key cannot be revoked that way. See R-6.

### Abuse and availability

#### TH-14: Rate-limit bypass

- **Component:** `ClientIpResolver`, `RedirectLimitFilter`, `ApiKeyLimitFilter`
- **Attack:** A client forges `X-Forwarded-For`, rotates addresses within its IPv6 block, or spreads requests over endpoints or instances.
- **Likelihood:** High. **Impact:** Medium.
- **Mitigations:**

- M-31: once a client IP exceeds the redirect limit, it gets 429 with `Retry-After`, while another IP still gets 302.
- M-32: from an untrusted address, changing `X-Forwarded-For` on each request does not avoid the redirect limit.
- M-33: from a trusted proxy, the client IP is the rightmost untrusted `X-Forwarded-For` address, so entries a client adds to the left have no effect.
- M-34: one API key's requests to create, details, delete and statistics share one limit; exceeding it returns 429 with `Retry-After`, and another key is unaffected.
- M-35: IPv6 addresses in the same /64 share one redirect limit, while IPv4-mapped IPv6 addresses are treated as their separate IPv4 addresses.
- M-46: a forwarded entry that is not an IP address literal is never resolved through DNS, and the socket address is used if the walk reaches it.

Limits are per instance, and distributed clients can exceed them in total. See R-7.

#### TH-15: Rate-limiter memory exhaustion

- **Component:** `RateLimiter`
- **Attack:** Requests from very many addresses, especially IPv6 blocks, create a bucket each until the instance runs out of memory. The architecture sets no bound on the number of buckets.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-36: the number of client-IP buckets never exceeds a configured maximum, even when more distinct addresses than that send requests, and new clients are still served.

Remove buckets that have fully refilled first, because that does not change any client's limit. Under a very large attack, evicting active buckets may reset some limits. That is preferable to an outage.

#### TH-16: Click flooding

- **Component:** `QueueingClickRecorder`, `ClickWriter`, `click_events`
- **Attack:** A script follows links repeatedly to inflate statistics, fill the queue so that genuine clicks are dropped, or grow the table. At the default limit, one IP can add 432,000 rows a day per instance.
- **Likelihood:** High. **Impact:** Medium.
- **Mitigations:**

- M-37: responses of 404, 410 and 429, and all `HEAD` requests, add no click to the statistics.
- M-38: when the click queue is full, the visitor still gets 302, the queue does not grow past its capacity, and `shortener_clicks_dropped_total{reason="queue_full"}` increases.
- M-39: repeated clicks with the same IP and user agent raise total clicks but count as one unique visitor.

M-31 caps the rate per address. Distributed flooding still distorts statistics. See R-8.

#### TH-17: Poisoned referrers

- **Component:** `QueueingClickRecorder`, `ClickWriter`, `StatsController`
- **Attack:** A forged `Referer` is overlong, malformed or contains markup. An unstorable value would make its whole batch fail, dropping up to 500 other clicks. Markup could run in a dashboard that displays it.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-40: a `Referer` that is malformed, or whose host exceeds 255 characters or contains characters not valid in a host name or IP literal, is recorded as a direct click, and other clicks in the same batch are stored.
- M-41: for a `Referer` with user information, a path and a query, only the lower-case host is stored and returned.

A well-formed but false referrer cannot be detected. See R-8.

#### TH-18: Expensive or slow requests

- **Component:** `BodyLimitFilter`, `LinkService`, `StatsService`, connection pool
- **Attack:** A client sends huge bodies, holds connections open with partial requests, sends many identical creates that wait on one lock, or runs large statistics queries to occupy the database.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-47: a request body over 16 KB is rejected with 413, with or without a `Content-Length` header.
- M-48: a connection that sends an incomplete request header is closed after the configured timeout.
- M-49: a URL of more than 2,048 characters is rejected with 400.
- M-50: 100 concurrent creates of the same URL by one key produce one link, and redirects during that time still return 302.
- M-51: a statistics period longer than 366 days is rejected with 400 before any click query runs.
- M-52: one API key can hold at most two of the four statistics permits; its third concurrent request gets 503 with `Retry-After`, while another key's request succeeds.

### Logs, privacy and information disclosure

#### TH-19: Log injection

- **Component:** `RequestIdFilter`, structured logging
- **Attack:** Line breaks, quotes or terminal codes in `X-Request-Id`, the path or a field create false log entries or break log processing.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-53: an `X-Request-Id` that is longer than 64 characters, or contains anything other than letters, digits, `-`, `_` and `.`, is replaced with a generated id in both the response and the logs.
- M-54: a request with encoded line breaks and quotes in its path, or escaped ones in its alias, produces only log lines that each parse as one JSON object, with no attacker-created entry or field.

#### TH-20: Exposure of raw personal data

- **Component:** logging, `ClickWriter`, `click_events`, metrics
- **Attack:** IP addresses, user agents, full referrers or tokens in long URLs reach logs, metrics or the database. Common routes are access logs, exception messages and JSON parser errors that quote the request body.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-55: after redirects with a known client IP, user agent and referrer, including rate-limited requests and failed click inserts, the raw IP and user agent appear in no table, log line or metric, and neither does the referrer's path or query.
- M-56: after successful, invalid and malformed-JSON create requests, no log line contains the submitted URL's query string.
- M-57: no application metric has a code, URL, API key or IP address as a label value.

Keep Tomcat's access log off, and check that the proxy's own logs meet the same privacy rules.

#### TH-21: Reversal of visitor hashes

- **Component:** `VisitorHasher`, `ShortenerProperties`
- **Attack:** Someone with the click table tries every IPv4 address with common user agents. This is quick if the salt is known or weak, and it reveals who followed which link.
- **Likelihood:** Low. **Impact:** High.
- **Mitigations:**

- M-58: startup fails if the visitor-hash salt has fewer than 32 characters.
- M-59: the same IP and user agent give the same hash under one salt and a different hash under another.
- M-60: no API response contains a visitor hash; statistics return only counts.

The hash is pseudonymous, not anonymous. See R-9.

#### TH-22: Leakage through errors and operational endpoints

- **Component:** `ProblemHandler`, Tomcat error valve, Actuator, OpenAPI
- **Attack:** An attacker causes errors to learn about SQL, classes or versions, or reads configuration and memory through Actuator.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-61: 400, 401, 404, 405, 415, 429, 500 and 503 responses, and responses to malformed HTTP requests, contain no stack trace, SQL, class name or server version.
- M-62: `/actuator/env`, `/actuator/heapdump`, `/actuator/loggers` and `/actuator/configprops` return 404.
- M-63: an anonymous health response contains no database, disk or component details.

Metrics and OpenAPI need no key. See R-10.

#### TH-23: Untraceable actions

- **Component:** `LinkService`, `ApiKeyFilter`
- **Attack:** A key holder denies creating a malicious link or deleting one, or an attack on authentication goes unnoticed.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-64: each successful create and delete writes one log line with the action, code, API key name and request id.
- M-65: each 401 response increases the HTTP request metric for status 401.

M-53 keeps request ids trustworthy. Deleted links stay in the database as further evidence.

#### TH-24: SQL injection

- **Component:** `LinkRepository`, `IdempotencyRepository`, `StatsRepository`
- **Attack:** SQL in a code, URL, `Idempotency-Key`, date or referrer changes a query.
- **Likelihood:** Low. **Impact:** High.
- **Mitigations:**

- M-66: SQL metacharacters in a URL's query and an `Idempotency-Key` are stored and returned unchanged, and in a code path they produce 404 with no change to the data.

All SQL must use bound parameters, with no request value concatenated into a statement.

## Changes needed to the architecture

These mitigations add to or tighten the current design. None changes the five requested operations.

| Mitigation | Change | Affected task |
|---|---|---|
| M-30 | Reject short keys before the database lookup | T-6 |
| M-35, M-46 | Handle IPv4-mapped addresses, and parse forwarded entries without DNS | T-7 |
| M-36 | Add a configurable maximum number of client-IP buckets; suggested default 100,000 | T-7 |
| M-40 | Validate the referrer host before queueing | T-17 |
| M-48 | Set an explicit Tomcat connection timeout; suggested default 10 s | T-1 |
| M-52 | Limit statistics permits per API key | T-20 |
| M-53 | Define the accepted `X-Request-Id` format | T-3 |
| M-58 | Require a minimum salt length, which the `compose.yaml` development value must also meet | T-1 |
| M-64 | Log creates and deletes with the key name | T-8, T-10 |

## Residual risks

These risks remain after the mitigations. Each needs acceptance by the service owner before public deployment.

- **R-1: Phishing and impersonation.** The service does not check destination reputation, look-alike aliases or brand names. Revoking a key does not disable its links, and there is no administrative delete. Operators need a documented takedown procedure that sets `deleted_at` directly in the database.
- **R-2: Indirect loops.** Loops through another shortener, or another host name or IP address for this service, are not detected. Browsers stop following them, and the redirect limit caps the load.
- **R-3: Links to internal hosts.** A link can send a visitor's browser to a private address. Other systems that fetch short links, such as chat previews, must protect themselves.
- **R-4: Enumeration.** Sequential codes are a requirement, so all destinations must be treated as public. Tell API users not to shorten URLs that contain secrets.
- **R-5: Unthrottled failed authentication.** Guessing a random key is impractical, but a flood of well-formed invalid keys still causes database lookups that compete with redirects. Limit these at the proxy and alert on 401 rates.
- **R-6: Key revocation needs a restart.** All instances must receive the new configuration, because an instance restarted with the old list can restore an old key. To revoke the only key, rotate it to a new value rather than emptying the list.
- **R-7: Limits are local.** With N instances, the effective limit can be N times the configured one, restarts reset it, and botnets avoid it. Volumetric attacks need protection at the network edge. If a proxy is not configured as trusted, all its visitors share one limit, so check this setting at deployment.
- **R-8: Statistics can be manipulated.** Distributed clicks and false referrers are indistinguishable from real ones, and a flood on one link can cause clicks on others to be dropped. Do not use the figures for billing. Monitor dropped clicks and table growth.
- **R-9: Visitor hashes may be personal data.** They are kept indefinitely with an unrotated salt, which allows long-term linking of visits. A privacy review should decide retention and rotation.
- **R-10: Public operational endpoints.** Metrics reveal traffic volume, and OpenAPI reveals the API's structure. Restrict `/actuator/prometheus` to the internal network at the proxy.
- **R-11: Transport and database privileges.** TLS, encryption of database traffic and backups, and a separate, less privileged runtime database account are deployment responsibilities. The application currently uses one account for both migrations and requests.