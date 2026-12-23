# Threat model: URL shortener service

This version covers release 1.2. It was last updated for 1.0, so it also adds what 1.1 introduced: links that differ in their fragment, and idle expiry.

## Scope and method

This model applies STRIDE to the design in `architecture.md`, as amended by the 1.1 and 1.2 change requests and impact analyses. Likelihood and impact are judgements for an internet-facing deployment, assuming the controls in the requirements but no others.

- **Likelihood:** Low (needs unusual access or effort), Medium (feasible for a motivated attacker), High (expected in normal operation).
- **Impact:** Low (nuisance), Medium (one owner affected, or degraded service), High (many owners affected, credentials or personal data exposed, or an outage).
- **Ids:** threats are `TH-n`, because the architecture uses `T-n` for tasks. Mitigations are `M-n`. Each is defined once and must be named by at least one test (NFR-31). `R-n` in this document is a residual risk, not one of the risks with the same prefix in the 1.1 impact analysis.
- **Stage:** M-37 to M-41, M-51 and M-52 belong to the analytics stage of 1.0, as do the statistics parts of M-20, M-21, M-24 and M-34. The rest of M-1 to M-66 belong to its core stage.
- **Version:** M-67 to M-73 describe what 1.1 already does. M-74 to M-108 belong to 1.2.
- **References:** FR-n and NFR-n are baseline requirements, CR-n are 1.1 change requirements, SR-n are 1.2 change requirements, and RK-n are risks in the 1.2 impact analysis.

### Terms

- **Operator:** someone who holds an operator key, the separate credential for blocking and unblocking. It is sent in `X-Operator-Key`.
- **Operator operations:** block, unblock and look up, for links and for API keys.
- **Link block and key block:** a block on one link, or on everything an API key has created or creates later. A link under either is a **blocked link**.
- **Idle link:** a link created with `idleExpiryDays`. Its **stop time** is its idle deadline plus the grace period, or `expiresAt` if that is earlier.

### Assets

- API keys, operator keys, database credentials and the visitor-hash salt
- The integrity of links: where a code sends visitors, and whether it works at all
- The integrity of blocks and of the records of who made them
- Each owner's link details and statistics
- Visitors' personal data: IP address, user agent and referrer
- Availability, especially of redirects

### Who may do what

| Caller | May | May not |
|---|---|---|
| Visitor | Follow any link that is active | See that a link is blocked, or why |
| API key holder | Create links; read and delete their own links, blocked or not | Block, unblock, or see who blocked a link and why |
| Operator | Block, unblock and look up any link or API key | Create links, or act as an owner |

### Trust boundaries

| Boundary | Untrusted input |
|---|---|
| Visitor to `GET /{code}` | Path, `Referer`, `User-Agent`, `X-Forwarded-For`, `Host`, `X-Request-Id` |
| API client to `/api/v1` | All of the above, plus body, query parameters, `X-API-Key` and `Idempotency-Key`. Key holders are authenticated but not trusted with other keys' data. |
| Operator client to the operator operations | The same headers, plus `X-Operator-Key`, code, key name and reason. Operators are trusted to decide what to block, but their input is validated and their actions are recorded. |
| Proxy to service | Forwarded headers, trusted only from configured addresses |
| Service to PostgreSQL | Stored URLs, referrers and reasons remain untrusted when read back |
| Deployment to service | Environment variables, metrics and logs |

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
| TH-25 Wrong link returned for a URL (1.1) | Tampering | Medium | Low |
| TH-26 Manipulation of idle expiry (1.1) | Tampering, denial of service | Medium | Medium |
| TH-27 Unauthorized blocking or unblocking (1.2) | Elevation of privilege | Low | High |
| TH-28 Theft or leakage of operator keys (1.2) | Information disclosure, elevation of privilege | Medium | High |
| TH-29 Misuse of blocking (1.2) | Denial of service, tampering | Medium | High |
| TH-30 Evading a block (1.2) | Tampering | High | High |
| TH-31 A block that is not in force (1.2) | Tampering | Medium | High |
| TH-32 Disclosure of a block (1.2) | Information disclosure | Medium | Low |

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

Redirecting to arbitrary sites is the product's purpose, so phishing remains possible. From 1.2, operators can stop a harmful link once it is reported; TH-29 to TH-31 cover how that can fail. See R-1.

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

Private hosts are accepted by design. Any future preview, scanning or reachability feature would need its own SSRF controls. Blocking in 1.2 does not fetch or check destinations. See R-3.

#### TH-25: Wrong link returned for a URL

- **Component:** `UrlPolicy`, `LinkRepository`
- **Attack:** Several people use one API key through an application. Whoever shortens a URL first decides which link the others receive for it. In 1.0 this included URLs that differed only in their fragment, so later requesters got a link to the wrong section or, in applications that keep their route in the fragment, the wrong page.
- **Likelihood:** Medium. **Impact:** Low.
- **Mitigations:**

- M-67: two create requests without an alias from one key, whose URLs differ only in their fragment, get different codes that each redirect to their own URL, also when version 1.0 created the first link.

A later requester still gets the first link's expiry settings and any block on it. See R-13.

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

Links that expired through lack of use count as expired here. M-95 covers blocked links. Look-alike aliases and brand names are not rejected at creation. See R-1.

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

An alias conflict does reveal that a code exists, but `GET /{code}` already shows that to anyone. Operators may act on any key's links by design; see TH-27 and TH-29.

### Idle expiry

#### TH-26: Manipulation of idle expiry

- **Component:** `LinkState`, `VisitTracker`, `VisitWriter`, `JdbcVisitStore`
- **Attack:** Someone tries to keep a link alive that should expire, to revive one that has expired, or to make a link in use expire. They may also visit many idle links while the database is slow, so that waiting visits fill the instance's memory.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-70: `HEAD` requests, details and statistics requests, creates that return the existing link, and redirect requests answered with 410 or 429 do not move a link's idle deadline.
- M-71: a visit that reaches storage after the link's stop time, or less than 5 seconds before it, does not make the link active again, and an earlier visit that is stored late never moves the idle deadline back.
- M-72: while visits cannot be stored, an active idle link still redirects with 302, and 10,000 visits to one link leave one waiting entry.

Anyone who can follow a link can keep it alive with ordinary `GET` requests. See R-12.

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

- M-29: every operation under `/api/v1` other than the operator operations returns 401 for a missing, unknown or revoked key, whether or not the code exists; no variant of their paths with a trailing slash, doubled slash or encoded character returns link data without a key.
- M-30: a key shorter than 32 characters gets 401 without a database query.

The request firewall answers some unsafe paths, such as those with an encoded slash, with 400 before it checks the key. That reveals nothing about links. M-74 and M-75 are the equivalent of M-29 for the operator operations.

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

### Operators and blocking

#### TH-27: Unauthorized blocking or unblocking

- **Component:** `OperatorKeyFilter`, `SecurityConfig`, `OperatorController`
- **Attack:** An anonymous caller or an ordinary key holder reaches an operator operation, through a path variant, a wrong order of the filter chains or a credential that serves both purposes. They stop other owners' links, unblock their own harmful link, or use the refusals to learn which codes and key names exist. Or they flood the operations with invalid credentials.
- **Likelihood:** Low. **Impact:** High, because one key block stops every link of an owner.
- **Mitigations:**

- M-74: every operator operation returns the same 401, apart from the request id, for no credential, an unknown operator key and a valid API key, whether or not the code or key name exists and whether or not the body is valid; nothing is changed or recorded.
- M-75: no variant of an operator path with a trailing slash, doubled slash or encoded character performs an action or returns data without a valid operator key.
- M-76: an operator key gets 401 from create, details, delete and statistics, whether it is sent in `X-API-Key` or in `X-Operator-Key`.
- M-77: startup fails if an operator key is also an API key, whether that API key is configured or only stored in the database, including when `SHORTENER_API_KEYS` is empty.
- M-78: without a configured operator key, the service starts, serves existing clients, and answers every operator operation with 401.
- M-79: refusing an operator request for its credential causes no database query.

#### TH-28: Theft or leakage of operator keys

- **Component:** `OperatorKeys`, `OperatorKeyFilter`, `ShortenerProperties`, logging, `compose.yaml`
- **Attack:** An operator key is read from logs, errors, URLs, the database or startup output. Or a weak key, the public development key or a withdrawn key still works. Whoever has it can do everything in TH-29.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-80: after successful, refused and invalid operator requests, the submitted operator key appears in no log line, metric, response body or database table, and no table contains its hash.
- M-81: a valid operator key sent as a query parameter instead of in `X-Operator-Key` gets 401.
- M-82: startup fails if an operator key has fewer than 32 characters or if an operator name or key is used twice; neither this output nor that of a failure under M-77 contains the key.
- M-83: after an instance restarts with an operator name removed or its key replaced, the old key gets 401 from it, and other operators' keys still work.
- M-84: the development operator key appears in no packaged configuration or migration.

As with API keys, length does not prove randomness, and TLS up to the proxy is a deployment responsibility. See R-6 and R-14.

#### TH-29: Misuse of blocking

- **Component:** `BlockService`, `OperatorController`
- **Attack:** An operator, or someone with a stolen operator key, blocks a competitor's or critic's links, blocks a large key, or unblocks harmful links. An outsider sends false reports so that an operator blocks a legitimate link. Or an operator simply picks the wrong code or key.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-85: a block or unblock whose reason is missing, blank, longer than 500 characters or contains a null character gets a 400 that names the reason, and nothing is changed or recorded.
- M-86: a block or unblock for a code or key name that does not exist gets 404, and nothing is changed or recorded.
- M-87: blocking and then unblocking a link or key leaves each affected link's code, destination, owner, `expiresAt`, deletion state and clicks unchanged, and links that are neither expired nor deleted redirect to their original URL again.
- M-88: unblocking does not make a link redirect if its owner deleted it, its `expiresAt` has passed, or it had already expired through lack of use when it was blocked.
- M-89: blocking something already blocked, or unblocking something not blocked, succeeds and is recorded but changes no state; in particular, it does not restart an idle period.
- M-90: an operator's lookup of a link shows the owning key's name, whether the link block, the key block or both apply, and the link's records.

M-105 makes each action attributable. Nothing in the service judges whether a block is justified. See R-14 and R-15.

#### TH-30: Evading a block

- **Component:** `LinkState`, `LinkRepository`, `LinkService`, `ApiKeyProvisioner`
- **Attack:** The owner of a blocked link shortens the URL again, rotates their key, deletes the link to free its alias, or waits for the block to interact with an expiry. They learn quickly that a link is blocked, because its details say so.
- **Likelihood:** High. **Impact:** High, because the harmful destination is reachable again.
- **Mitigations:**

- M-91: a create request without an alias that matches the same key's blocked, unexpired and undeleted link returns that link with 200 and creates nothing, also when the link's idle deadline has passed during the block.
- M-92: every link of a blocked key gives 410, whether it was created before or after the block, and with or without an alias.
- M-93: a key block stays in force after the key's secret is replaced under the same name and after the key is revoked, and a key that is already revoked can be blocked.
- M-94: when a link block and a key block both apply, removing either one leaves the link at 410.
- M-95: after its owner deletes a blocked link, its code still gives 410, also once the block is removed, and an alias equal to the code of a blocked link is rejected with 409 whether or not that link was deleted.

A link block covers one link, not its destination, so several ways round it remain. See R-16.

#### TH-31: A block that is not in force

- **Component:** `BlockService`, `BlockRepository`, `LinkState`, `RedirectController`
- **Attack:** An operator believes that a harmful link is stopped while it still redirects: one instance does not know about the block, the action failed, or a cached answer is reused. An attacker can make a failure more likely by sending heavy traffic to the link while it is being blocked.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-96: after a link block or key block is confirmed, every `GET` and `HEAD` for an affected link that any 1.2 instance then receives gets 410.
- M-97: a block or unblock that cannot be completed because the database is unavailable, overloaded or holding a lock gets 503 and is never confirmed.
- M-98: a block or unblock and its record are stored together; if the record cannot be written, the block state does not change.
- M-99: unblocking a key that takes longer than the configured limit leaves all its links blocked and writes no record.
- M-100: the 302 of an active link and the 410 of a blocked link both carry `Cache-Control` with `no-store`, so that neither answer is reused after a block or unblock.

Instances of 1.1 ignore blocks, and a restored backup forgets them. See R-17. A 503 does not prove that nothing happened. See R-18.

#### TH-32: Disclosure of a block

- **Component:** `RedirectController`, `LinkDetailsResponse`, `BlockService`
- **Attack:** A visitor or another key holder learns that a link was blocked, which can harm its owner's reputation. Or an owner learns which operator acted and why, and puts pressure on them or adapts.
- **Likelihood:** Medium. **Impact:** Low.
- **Mitigations:**

- M-101: the 410 for a blocked link has the same status, headers and body as the 410 for an expired and for a deleted link, apart from request-specific values, and counts as `gone` in the redirect metric.
- M-102: the details of a blocked link show its owner the status `blocked`, but not the reason, the operator, or whether the link or the key is blocked.
- M-103: details, delete and statistics requests for another key's blocked link return a 404 identical to that for a missing code, apart from the request id and path.
- M-104: the log line for a block or unblock does not contain the reason.

Someone who saw a link work and then finds a 410 can suspect a block but cannot tell it from a deletion or expiry. Public metrics can show that operators are active. See R-10.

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

Limits are per instance, and distributed clients can exceed them in total. See R-7. The operator operations have no rate limit. See R-14.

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

- **Component:** `BodyLimitFilter`, `LinkService`, `StatsService`, `BlockRepository`, connection pool
- **Attack:** A client sends huge bodies, holds connections open with partial requests, sends many identical creates that wait on one lock, or runs large statistics queries to occupy the database. Since 1.1 they can also create thousands of links that differ only in the fragment, to slow the duplicate check, or send an extreme number as `idleExpiryDays`. Since 1.2, repeated operator actions can pile up records for one link.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-47: a request body over 16 KB is rejected with 413, with or without a `Content-Length` header.
- M-48: a connection that sends an incomplete request header is closed after the configured timeout.
- M-49: a URL of more than 2,048 characters is rejected with 400.
- M-50: 100 concurrent creates of the same URL by one key produce one link, and redirects during that time still return 302.
- M-51: a statistics period longer than 366 days is rejected with 400 before any click query runs.
- M-52: one API key can hold at most two of the four statistics permits; its third concurrent request gets 503 with `Retry-After`, while another key's request succeeds.
- M-68: with 10,000 links of one key that differ only in their fragment, the duplicate check uses the index `links_dedupe_fragment_idx`.
- M-69: an `idleExpiryDays` that is not a whole number from 1 to 365, including `1e999999999`, is rejected with a 400 that names the field.
- M-108: an operator's lookup of a link with 10,000 records is answered within the query timeout.

### Logs, privacy and information disclosure

#### TH-19: Log injection

- **Component:** `RequestIdFilter`, structured logging
- **Attack:** Line breaks, quotes or terminal codes in `X-Request-Id`, the path or a field create false log entries or break log processing.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-53: an `X-Request-Id` that is longer than 64 characters, or contains anything other than letters, digits, `-`, `_` and `.`, is replaced with a generated id in both the response and the logs.
- M-54: a request with encoded line breaks and quotes in its path, or escaped ones in its alias, produces only log lines that each parse as one JSON object, with no attacker-created entry or field.

#### TH-20: Exposure of raw personal data

- **Component:** logging, `ClickWriter`, `click_events`, `VisitWriter`, metrics
- **Attack:** IP addresses, user agents, full referrers or tokens in long URLs reach logs, metrics or the database. Common routes are access logs, exception messages and JSON parser errors that quote the request body. Idle expiry adds a second path that stores something about each visit.
- **Likelihood:** Medium. **Impact:** High.
- **Mitigations:**

- M-55: after redirects with a known client IP, user agent and referrer, including rate-limited requests and failed click inserts, the raw IP and user agent appear in no table, log line or metric, and neither does the referrer's path or query.
- M-56: after successful, invalid and malformed-JSON create requests, no log line contains the submitted URL's query string.
- M-57: no application metric has a code, URL, API key or IP address as a label value.
- M-73: apart from its click, following an idle link stores nothing except the time of the link's latest visit.

Keep Tomcat's access log off, and check that the proxy's own logs meet the same privacy rules. Reasons for blocks are free text and can contain personal data. See R-19.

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

- **Component:** `LinkService`, `ApiKeyFilter`, `BlockService`, `block_records`
- **Attack:** A key holder denies creating a malicious link or deleting one, an operator denies blocking or unblocking one, or an attack on authentication goes unnoticed.
- **Likelihood:** Medium. **Impact:** Medium.
- **Mitigations:**

- M-64: each successful create and delete writes one log line with the action, code, API key name and request id.
- M-65: each 401 response increases the HTTP request metric for status 401.
- M-105: each successful block and unblock adds one record with the operator's name, the time, the reason, the action and the target, and writes one log line with the action, target and operator's name.
- M-106: records are still shown by the lookup after a restart, after the block is removed and after the operator's key is withdrawn.

M-53 keeps request ids trustworthy. Deleted links stay in the database as further evidence. A record names a credential, so it identifies a person only if each operator has their own.

#### TH-24: SQL injection

- **Component:** `LinkRepository`, `IdempotencyRepository`, `StatsRepository`, `BlockRepository`
- **Attack:** SQL in a code, URL, `Idempotency-Key`, date, referrer, key name or reason changes a query.
- **Likelihood:** Low. **Impact:** High.
- **Mitigations:**

- M-66: SQL metacharacters in a URL's query and an `Idempotency-Key` are stored and returned unchanged, and in a code path they produce 404 with no change to the data.
- M-107: SQL metacharacters in the reason for a block are stored and returned unchanged, and in the code or key name of an operator request they change nothing.

All SQL must use bound parameters, with no request value concatenated into a statement.

## Changes needed to the architecture

### Version 1.0

These mitigations added to or tightened the original design. None changed the five requested operations.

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

### Version 1.2

The 1.2 impact analysis already contains the design for M-74 to M-108. Two existing protections must also be carried over, because the operator operations have a filter chain of their own (task T-7 of that analysis):

- **M-47:** the body limit is a filter in the API-key chain today, so the operator chain needs it too.
- **M-61:** the operator chain writes its own 401, in the same problem format and without internal details.

## Residual risks

These risks remain after the mitigations. Each needs acceptance by the service owner before public deployment.

- **R-1: Phishing and impersonation.** The service does not check destination reputation, look-alike aliases or brand names, so a harmful link works until someone reports it and an operator blocks it. Operators can now do that without the database, and a key block stops all of a key's links. Revoking a key alone still leaves its links working. The one-hour target for confirmed reports depends on people, and the service cannot guarantee it.
- **R-2: Indirect loops.** Loops through another shortener, or another host name or IP address for this service, are not detected. Browsers stop following them, and the redirect limit caps the load.
- **R-3: Links to internal hosts.** A link can send a visitor's browser to a private address. Other systems that fetch short links, such as chat previews, must protect themselves.
- **R-4: Enumeration.** Sequential codes are a requirement, so all destinations must be treated as public. Tell API users not to shorten URLs that contain secrets.
- **R-5: Unthrottled failed authentication.** Guessing a random key is impractical, but a flood of well-formed invalid API keys still causes database lookups that compete with redirects. Limit these at the proxy and alert on 401 rates. Invalid operator keys cause no lookup (M-79), but attempts with them are not throttled either.
- **R-6: Key revocation needs a restart.** All instances must receive the new configuration, because an instance restarted with the old list can restore an old API key. To revoke the only API key, rotate it to a new value rather than emptying the list. A withdrawn operator key keeps working on each instance until that instance has restarted. Unlike the API key list, an empty operator list does withdraw every operator key.
- **R-7: Limits are local.** With N instances, the effective limit can be N times the configured one, restarts reset it, and botnets avoid it. Volumetric attacks need protection at the network edge. If a proxy is not configured as trusted, all its visitors share one limit, so check this setting at deployment.
- **R-8: Statistics can be manipulated.** Distributed clicks and false referrers are indistinguishable from real ones, and a flood on one link can cause clicks on others to be dropped. Do not use the figures for billing. Monitor dropped clicks and table growth.
- **R-9: Visitor hashes may be personal data.** They are kept indefinitely with an unrotated salt, which allows long-term linking of visits. A privacy review should decide retention and rotation.
- **R-10: Public operational endpoints.** Metrics reveal traffic volume, and OpenAPI reveals the API's structure. From 1.2, OpenAPI also describes the operator operations, and the request metrics by route can show when operators block something, though not what. Restrict `/actuator/` and `/v3/` to the internal network at the proxy.
- **R-11: Transport and database privileges.** TLS, encryption of database traffic and backups, and a separate, less privileged runtime database account are deployment responsibilities. The application currently uses one account for both migrations and requests. Anyone with write access to the database can still change blocks and records without a trace in the service. Operators no longer need such access for takedowns, so it can be limited to maintenance, restores and rollbacks.
- **R-12: Idle expiry is not a security control (1.1).** Anyone, including a bot, can keep an idle link alive with `GET` requests. The reverse also happens: links in use can expire if visits cannot be stored for about as long as the grace period, or are lost in a crash. During such a failure, waiting visits have no size limit, so memory use grows with the number of different idle links visited. Changing the grace period can revive expired links, or change whether a link counted as expired when it was blocked. Alert on `shortener_visits_oldest_age_seconds`, and use the same grace period on all instances.
- **R-13: Shared links keep the first requester's conditions (1.1, extended in 1.2).** When a create returns an existing link, its expiry settings stay as they are, even if the request asked for others. If that link is blocked, the 200 response does not say so. A blocked key's new links also look normal in the create response. Clients can check the link's details. Applications that shorten URLs for several people with one key should know this.
- **R-14: One operator key has full power over blocking (1.2).** It can block any link or key, or unblock a harmful one, without a second approval, a rate limit or an alert. Refused attempts are counted as 401 but not recorded. Restrict the operator paths at the proxy, give each operator their own key, and review the records and log lines regularly.
- **R-15: False reports and mistakes (1.2).** Reports are confirmed outside the service, so a convincing false report can stop a legitimate link, and a key block multiplies the damage. Unblocking restores the links but not the visits lost meanwhile, and `expiresAt` keeps running during a block. Unblocking a key with very many idle links can exceed its time limit, and the links then stay blocked until it succeeds. The runbook must cover checking the owning key before a block, and undoing one.
- **R-16: A blocked destination can come back (1.2).** A block covers a link or a key, not a site. After a link block, the same key can shorten the URL again with an alias or a small change. It can also delete the blocked link and repeat the original request, or repeat it once the link's `expiresAt` has passed, because only undeleted and unexpired links match. A key block stops all of these, but not another key, or a new key name given to the same client. A blocked key can still create links, which take up codes and aliases although they never redirect; revoke the key as well to prevent that.
- **R-17: Blocks do not hold everywhere (1.2).**
  - Instances of 1.1 ignore blocks, during the upgrade and after a rollback. Do not rely on a block until every instance runs 1.2, and stop blocked links with the documented statement before a rollback. Even then, an owner can shorten the URL again on 1.1.
  - A restored backup or a failover that loses data forgets recent blocks. Repeat them from the log lines before letting traffic in.
  - A redirect already in progress when a block is confirmed can still return 302.
  - In rare cases, a create on 1.1, or one at the moment a block commits, leaves a second link for the same URL. It must be blocked separately.
- **R-18: Uncertain result of a failed action (1.2).** If the reply from the database is lost, an operator gets 503 although the block or unblock took effect and was recorded. Look the target up, or repeat the action, which is harmless.
- **R-19: Records are kept indefinitely (1.2).** Reasons and operator names have no automatic deletion, and a reason can contain personal data or a harmful URL. Tell operators to keep personal data out of reasons, and treat reasons as untrusted text wherever they are displayed.
- **R-20: Owners are not notified, but can find out (1.2).** An honest owner learns of a block only by reading the link's details, and is not told why. A malicious owner can poll the details, notice the block at once and move on to another link or key. After blocking a link, check whether a key block is needed too.

## Changes in this version

### Changed mitigations

- **M-29** no longer holds as written. It said that every operation under `/api/v1` returns 401 without a valid API key. The operator operations are under the same path but accept only an operator key, so M-29 now excludes them. M-74 and M-75 give them the equivalent protection.

All other mitigations from M-1 to M-66 keep their id and text.

### New for 1.1

- **Threats:** TH-25 (wrong link returned for a URL) and TH-26 (manipulation of idle expiry).
- **Mitigations:** M-67 (fragments), M-68 and M-69 (expensive requests, under TH-18), M-70 to M-72 (idle expiry) and M-73 (visit data, under TH-20). The released service already behaves this way; the tests need to name these ids.
- **Residual risks:** R-12 and R-13.

### New for 1.2

- **Threats and their mitigations:**
  - TH-27, unauthorized blocking or unblocking: M-74 to M-79
  - TH-28, theft or leakage of operator keys: M-80 to M-84
  - TH-29, misuse of blocking: M-85 to M-90
  - TH-30, evading a block: M-91 to M-95
  - TH-31, a block that is not in force: M-96 to M-100
  - TH-32, disclosure of a block: M-101 to M-104
- **Mitigations for existing threats:** M-105 and M-106 (TH-23), M-107 (TH-24) and M-108 (TH-18).
- **Residual risks:** R-14 to R-20.
- **For the service owner to decide:** R-16 includes two ways round a link block that the impact analysis does not list among its accepted gaps. The owner can delete the blocked link, or wait for its `expiresAt`, and then repeat the same request. Both follow from SR-12, which covers only undeleted and unexpired links. No mitigation is added, because that would go beyond the requirements.

### Changed threats

- **TH-1:** refers to blocking as the response to a harmful link.
- **TH-18, TH-20, TH-23 and TH-24:** extended to idle expiry, fragments or operator actions.
- **TH-5, TH-7, TH-9, TH-12 and TH-14:** notes added on 1.1 or 1.2 behaviour. The threats are the same.

### Residual risks

- **Closed in part, R-1:** takedowns no longer need the database, and all links of a key can be stopped at once. The rest of R-1 is reduced but remains.
- **Reduced, R-11:** operators no longer need database access for takedowns.
- **Extended, R-5, R-6 and R-10:** they now cover operator keys and the operator operations. R-10 also recommends restricting `/v3/` and all of `/actuator/`, as the operations guide already does.
- **Unchanged:** R-2, R-3, R-4, R-7, R-8 and R-9.