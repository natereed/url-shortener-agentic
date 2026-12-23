# Change requirements: URL shortener 1.1

This document turns the 1.1 request into testable changes to the released service (1.0). `FR-n` and `NFR-n` refer to the baseline `requirements.md`, and `M-n` to its threat model. Every baseline requirement not named here stays in force unchanged.

**Terms**

- **Fixed expiry:** the time in a link's `expiresAt`, whether the client sent it or it came from the configured default (FR-9).
- **Idle period:** `idleExpiryDays` × 24 hours.
- **Visit:** a `GET /{code}` request answered with 302, whether or not its click event is stored.
- **Idle deadline:** the time of the link's latest visit, or its creation time if it has none, plus the idle period.
- **Idle link:** a link created with `idleExpiryDays`.

## What the baseline does today

These facts from the code affect the requirements below.

- The fragment is removed before URLs are compared (FR-16), so the reported bug is specified behaviour. The baseline's open question 2 predicted it. FR-16 itself must change.
- Two existing tests assert the faulty behaviour: `CreateLinkTest.returnsDuplicate`, and three rows of `UrlPolicyTest.normalizes`.
- The rule for whether a link is active exists twice: in `Link.status`, used by redirects and details, and again in the SQL of the duplicate check. It has no single owner yet.
- Existing tests check that the create response has exactly five fields, and that details equal that response plus `status`.

## Requirements

### 1. Links to different fragments

- CR-1: When a request has no alias, and the same key's active generated-code links for that URL all have a different fragment, the service creates a new link and returns 201. *Changes FR-16; narrows the match in FR-10.*
- CR-2: A URL with a fragment and the same URL without one are different for the duplicate check, in either order of creation. *Changes FR-16.*
- CR-3: Repeating a create request with the same URL, including the fragment, returns the existing active link with 200 and creates nothing. *Preserves FR-10.*
- CR-4: Fragments are compared character by character, with no change of case or decoding. The scheme, host, default port, path and query are compared as before. *Changes FR-16 for the fragment only.*
- CR-5: CR-1 to CR-4 also hold when the existing link was created by 1.0. An exact repeat of its URL returns that link, and a different fragment gets a new one. *Extends FR-10 and FR-16 to existing data.*
- CR-6: CR-5 also holds for links that a 1.0 instance creates after the database is upgraded, while old and new instances run side by side. *Extends FR-10 and NFR-19.*
- CR-7: The upgrade changes no existing link's code, `url`, `createdAt`, `expiresAt`, deletion time, owner or clicks. *Preserves FR-26, FR-31, FR-49 and NFR-18.*
- CR-8: Concurrent create requests for the same URL and fragment by one key still produce one link, including across instances. Concurrent requests for different fragments produce one link per fragment. *Preserves FR-10 and NFR-19.*

### 2. One owner for a link's state

- CR-9: One component decides whether a link is active, expired or deleted. Redirects, link details and the duplicate check all use its decision, and no other code repeats the rule. *Preserves FR-10, FR-11, FR-28, FR-29 and FR-32.*
- CR-10: This step changes no observable behaviour. The test suite as it stands after item 1 passes without edits, before any item 3 behaviour is added. *Preserves all FRs and NFRs.*

### 3. Links that expire when unused

**Creating**

- CR-11: `POST /api/v1/links` accepts an optional `idleExpiryDays`, a whole JSON number from 1 to 365, with or without an alias. A valid request that creates a link returns 201 and stores the setting. *Extends FR-1 and FR-3.*
- CR-12: An `idleExpiryDays` that is below 1, above 365, fractional or not a JSON number (including a string such as `"30"`) gets 400 `validation-error` naming `idleExpiryDays`. *Extends FR-55.*
- CR-13: An absent or `null` `idleExpiryDays` creates a link without idle expiry. *Extends the baseline's rule for `null`.*
- CR-14: `idleExpiryDays` is part of the body for idempotent retries. The same `Idempotency-Key` and body replay the original response, and a different `idleExpiryDays` gets 422. *Extends FR-17 and FR-18.*
- CR-15: An `Idempotency-Key` recorded by 1.0 still replays its original status and body after the upgrade, for the rest of its retention period, when the same body without `idleExpiryDays` is sent. *Preserves FR-17.*

**Expiring**

- CR-16: An idle link expires when the current time reaches its idle deadline. From then on, `GET /{code}` returns 410 `link-gone`. *Extends FR-28 and the definition of an active link.*
- CR-17: Each visit to an active idle link restarts the idle period from the time of that visit. *New; extends FR-26.*
- CR-18: A link with both an idle period and a fixed expiry expires at whichever comes first. No visit extends it past its `expiresAt`. *Extends FR-7, FR-9 and FR-28.*
- CR-19: Once an idle link has expired, it never becomes active again, whatever requests follow. *New; extends FR-28.*
- CR-20: Only visits restart the idle period. Responses of 404, 410, 429 and 5xx, `HEAD` requests, and details, statistics and create requests do not. *New; consistent with FR-37.*
- CR-21: An expired idle link never matches the duplicate check, so the same request creates a new link with 201. *Extends FR-11.*
- CR-22: An expired idle link keeps its code, details, statistics and stored clicks, and its owner can still delete it. *Extends FR-6, FR-32, FR-33, FR-49 and NFR-18.*

**Showing**

- CR-23: Details of an idle link include `idleExpiryDays` with the value that was set. *Extends FR-31.*
- CR-24: Details of an active idle link include `idleExpiresAt`, the UTC time at which it will expire if it gets no more visits. This is the earlier of its idle deadline and its `expiresAt`. *Extends FR-31.*
- CR-25: `status` is `expired` for a link that expired through disuse, and `deleted` still takes precedence. No new status value is added. *Extends FR-32.*
- CR-26: In normal operation, `idleExpiresAt` reflects a visit within 5 seconds. *Extends NFR-23.*

**Reliability**

- CR-27: A redirect of an idle link never waits for a database write. It returns 302 while the link is active, even when writes are slow or failing. *Preserves NFR-12.*
- CR-28: While no instance crashes, an idle link that received a visit less than one idle period ago, and has not reached its fixed expiry, is never treated as expired. This applies to redirects, details and the duplicate check. *New; extends FR-26.*
- CR-29: CR-28 holds when the visit's click event was dropped, whether because the queue was full or because inserts failed. *New; narrows the effect of FR-39 and NFR-14.*
- CR-30: CR-28 holds when recording the visit is delayed. *New; extends NFR-12.*
- CR-31: CR-28 holds when consecutive visits are served by different instances sharing the database. *Extends NFR-19.*
- CR-32: A graceful shutdown that completes within its configured limit loses no visit's effect on the idle period. *Extends NFR-13.*
- CR-33: An instance crash can lose only the effect of visits that were not yet stored. The link may then expire as if those visits had not happened, but never earlier than that. *New; extends the baseline's assumption on click loss.*
- CR-34: The design and the operations guide state how CR-28 to CR-32 are ensured and what a crash or a forced stop can lose, including the longest normal interval of visits at risk. *New.*
- CR-35: Redirects of idle links meet the existing target: server-side p95 of at most 50 ms and p99 of at most 100 ms, at 500 per second on one instance with one million links. *Extends NFR-20.*

### 4. Upgrade, tests and documentation

**Upgrade**

- CR-36: Starting 1.1 on a 1.0 database that holds links in every state, clicks and idempotency records applies the new migrations successfully. V1 to V4 stay unchanged. *Preserves NFR-18.*
- CR-37: The upgrade completes with the default configuration on a database with one million links and one million clicks. *New; uses the volume in NFR-20 and NFR-22.*
- CR-38: Running 1.0 instances keep creating, redirecting, reading and deleting links during and after the database upgrade, so a rolling deployment needs no downtime. *New; extends NFR-19.*
- CR-39: Links created before the upgrade have no idle period and never expire through disuse. *Preserves FR-9 and FR-28.*

**Tests**

- CR-40: A regression test reproduces the reported bug: it fails on the released 1.0 code and passes with the fix. *Extends NFR-31.*
- CR-41: `mvn verify` includes tests that upgrade a database already holding 1.0 data and check CR-5, CR-7, CR-15 and CR-39. *Extends NFR-30.*
- CR-42: Every requirement in this document, and every mitigation for a risk identified in this change, is covered by at least one named test. Requirements about documents or manual runs are covered by a recorded check instead. *Extends NFR-31.*
- CR-43: The load tests are run, and the test report gives measured redirect p95 and p99 against the NFR-20 targets, before and after item 3. If a "before" run is not possible, the report says why. *Extends NFR-20.*

**Documentation**

- CR-44: The API contract and the published OpenAPI document describe the new fragment comparison, `idleExpiryDays`, `idleExpiresAt` and idle expiry, and they agree with each other. *Extends FR-56 and NFR-32.*
- CR-45: The README and the operations guide describe the new behaviour, the upgrade and the crash loss in CR-33. *New.*
- CR-46: The contract and the README say that a path with an encoded slash, such as `/a%2Fb`, gets 400 `malformed-request`, and that other values that cannot be a code get 404. The contract no longer contradicts itself on this. *Corrects the documentation of FR-27 and FR-54.*
- CR-47: The service still answers 400 `malformed-request` to `/a%2Fb`. *Preserves current behaviour and M-29.*
- CR-48: The documented example requests work against `docker compose up` on a clean checkout. *Preserves NFR-29.*

## Unchanged behaviour

Existing clients rely on the following, and it must stay as it is.

- **Existing links.** Every code already issued keeps its destination and state. This includes links whose creator received the wrong link because of the bug.
- **Requests without `idleExpiryDays`.** They have the same statuses, response fields and expiry as in 1.0, apart from the fragment fix. Details of a link without idle expiry have exactly the 1.0 fields.
- **Create response.** It keeps its five fields: `code`, `shortUrl`, `url`, `createdAt` and `expiresAt` (FR-1).
- **Meaning of `expiresAt`.** It remains the fixed expiry and never moves (FR-7 to FR-9).
- **Duplicate check.** Apart from the fragment, URL comparison is unchanged. Links with an alias, other keys' links, and expired or deleted links never match (FR-10, FR-11).
- **Idempotent retries.** They are checked first, replay the original response even after expiry or deletion, and are scoped to the API key (FR-17 to FR-20).
- **Redirects.** They return 302 with the URL exactly as submitted, including its fragment, and `Cache-Control: no-store` (FR-26, FR-30). Unknown codes give 404, and expired or deleted links give 410 (FR-27 to FR-29).
- **Privacy of link state.** 404 and 410 redirect responses reveal no expiry or visit times (M-17). Another key's link looks like a missing one (FR-36).
- **Codes and aliases.** Generation, reserved words and permanent reservation are unchanged (FR-3 to FR-6, FR-21 to FR-25).
- **Clicks and statistics.** Figures, periods, the bounded queue, and the counting of dropped clicks are unchanged (FR-37 to FR-49).
- **Personal data.** No new visitor data is stored. Raw IP addresses, user agents and full referrers still never are (NFR-9, NFR-10).
- **Authentication, rate limits and error format** (FR-50 to FR-55), including every existing problem `type`.
- **Existing metrics, log messages and configuration settings** keep their names, meanings and defaults (NFR-24, NFR-28).
- **Stack and architecture decisions** that the request does not change.

## Assumptions

**Fragments**

- An empty fragment counts as a difference, so `https://example.com/a#` and `https://example.com/a` get different links. The request asks for exact matching.
- The two existing tests that assert the faulty comparison are changed as part of item 1. "Unedited" in item 2 therefore means the suite as it stands after item 1.
- A user who received the wrong link under 1.0 shortens the URL again to get a correct one. The rejected URL was never stored, so past cases cannot be repaired.

**Idle expiry**

- A day is exactly 24 hours, not a calendar day, and no time zone applies.
- The period starts at creation, so a link that is never visited expires one idle period after it was created.
- As with `expiresAt`, a link is expired at the exact moment of its deadline, not just after it.
- A whole number written with a decimal point, such as `30.0`, is accepted, because JSON Schema treats it as an integer.
- The configured default expiry still applies to a link with `idleExpiryDays` but no `expiresAt`. Whichever comes first ends the link.
- `idleExpiryDays` is set only at creation. There is no configured default for it.
- For an expired or deleted idle link, details still show `idleExpiryDays`, and `idleExpiresAt` shows the last calculated time.
- Automated visits count, because the service does not filter bots or link previews.
- 1.0 ignored `idleExpiryDays` as an unknown field. It is assumed that no client sends it already.

**Operation**

- Instances' clocks are synchronised, as fixed expiry already requires.
- A visitor who gets 503 during a database outage has not made a visit, so a link can reach its idle deadline during an outage.
- 1.0 instances know nothing of idle expiry. Clients should use `idleExpiryDays` only once every instance runs 1.1, and a rollback to 1.0 suspends idle expiry. The operations guide says so.
- A shutdown that is killed or exceeds its limit is treated like a crash (CR-33).
- Load-test figures are measured on one machine shared by client and server, as in the 1.0 report, so they are indicative.

## Open questions

Each question has a working assumption, so none blocks design or implementation.

1. **Should a `HEAD` request or a link preview keep a link alive?** Assumed: `HEAD` does not, because it records no click today. Previews and bots that send `GET` do, so a link can stay alive without human visitors.
2. **What should happen when a duplicate request has a different `idleExpiryDays`, or none?** Assumed: the existing link is returned with 200 and its setting is unchanged, as already happens with a different `expiresAt`. A client that sends no `idleExpiryDays` may therefore receive an idle link that the same key created earlier.
3. **Should returning an existing idle link to a duplicate request restart its idle period?** Assumed: no, because only visits do. The caller may receive a link that is close to expiring, and can check its details.
4. **Should the create response also show the idle setting?** Assumed: no. The request asks for it only in link details, and an idempotent replay would return an outdated `idleExpiresAt`.
5. **Is `expiresAt: null` acceptable for a link that has only an idle period?** Assumed: yes. It then means "no fixed expiry", and the documentation says so. Showing a moving time there would change the meaning of an existing field. A client that reads `null` as "never expires" would be wrong for these links only.
6. **What should an idempotent retry return if 1.0 recorded the wrong link for it?** Assumed: the original response, as FR-17 promises, until the record expires after 24 hours by default. A request with a new key, or none, gets the correct link.
7. **How much idle-period loss in a crash is acceptable?** Assumed: about the same few seconds of visits that clicks can lose in normal operation. With a minimum period of one day, this matters only for a link whose latest visits all fall in that interval and which then gets no other visit before its earlier deadline.
8. **Should owners be warned before a link expires through disuse, or be able to restore it?** Assumed: no. They can read `idleExpiresAt`, and an expired link stays expired.

## Out of scope

- Durable click delivery, such as an outbox, in place of the in-memory queue.
- A global counter for multi-region operation.
- Editing links, including adding, changing or removing `idleExpiryDays` on an existing link.
- Restoring expired or deleted links, and notifying owners about expiry.
- Private links, a user interface and key management.
- A configurable default idle period.
- Finding or repairing links that were mixed up under 1.0.
- Changing how the service answers paths with an encoded slash.
- Filtering bots and link previews.
- Rate limits shared across instances.
- Tidying code that these changes do not touch.