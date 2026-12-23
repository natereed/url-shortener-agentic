# Change request: URL shortener 1.1

This document turns the 1.1 request into changes to the released service. FR-n and NFR-n refer to the baseline `requirements.md`. Anything not mentioned here stays as the baseline describes it. Values marked *(assumed)* are not in the request and are explained under Assumptions or Open questions.

**Terms**

- **Fragment:** the part of a URL from the first `#` onwards.
- **Idle link:** a link created with `idleExpiryDays`.
- **Visit:** a `GET /{code}` request that is answered with 302. Its time is the time of the redirect.
- **Idle deadline:** the time of the latest visit, or of creation if there is none, plus `idleExpiryDays` periods of 24 hours.
- **Grace period:** a configured time after the idle deadline during which the link still works.
- **Stop time:** the idle deadline plus the grace period, or `expiresAt` if that is earlier.

## Change requirements

### Links that differ in their fragment (bug)

- CR-1: Two create requests without an alias, from the same API key, whose URLs differ only in their fragment produce two links with different codes. Each redirects to its own URL. *Changes FR-16, which removes the fragment, and so changes which links match under FR-10. Replaces baseline open question 2.*
- CR-2: A create request without an alias for the same URL, fragment included, as an active link without an alias of the same key returns that link with 200 and creates nothing. Concurrent requests still produce one link. *Preserves FR-10 and NFR-19.*
- CR-3: Fragments are compared exactly as submitted, including letter case and percent-encoding. The scheme, host and default port are still normalized, and the path and query are still compared unchanged. *Changes FR-16 for the fragment only.*
- CR-4: CR-1 to CR-3 also hold when the existing link was created by version 1.0. For example, if 1.0 created a link for `/guide#install`, a request for `/guide#troubleshooting` or `/guide` creates a new link, and a request for `/guide#install` returns the existing one. *Extends FR-10 and FR-16 to existing data.*
- CR-5: Every link that exists before the upgrade keeps its code, destination, owner, creation time, expiry, deletion state and clicks. *Preserves FR-26, FR-31, FR-49 and NFR-18.*

### One owner for a link's state (refactor)

- CR-6: One component decides whether a link is active, expired or deleted. The redirect, the link details and the duplicate check all use its decision, so they agree about the same link at the same moment. *Preserves FR-10, FR-11, FR-28, FR-29 and FR-32.*
- CR-7: This step changes no observable behaviour. The tests that exist when the step starts pass without being edited. *Preserves all FRs and NFR-30.*

The baseline applies the active/expired rule in two places: `Link.status`, used by redirects and details, and the query in `LinkRepository.findActiveDuplicate`. The impact analysis should confirm this.

### Creating a link with idle expiry

- CR-8: `POST /api/v1/links` accepts an optional `idleExpiryDays`, a whole number from 1 to 365, with or without an alias. The link is created with that setting. *Extends FR-1 and FR-3.*
- CR-9: An `idleExpiryDays` that is below 1, above 365, not whole, or not a JSON number is rejected with 400, and the error names the field. If other fields are also invalid, all are reported together. *Extends FR-55.*
- CR-10: An absent or `null` `idleExpiryDays` means no idle expiry. Such links, including all links created before the upgrade, never expire through lack of use. *Preserves FR-7, FR-9 and FR-28.*
- CR-11: `idleExpiryDays` is part of the body that is compared for an `Idempotency-Key`. Reusing the key with a different `idleExpiryDays` gives 422, and an identical retry returns the original status and body. *Extends FR-17 and FR-18.*
- CR-12: An idempotent create completed by version 1.0 and retried unchanged after the upgrade, within the retention period, still returns its original status and body. *Preserves FR-17.*
- CR-13: If a create request matches an active link under CR-2 but has a different `idleExpiryDays`, or none, the existing link is returned with 200 and its idle setting and deadline are unchanged *(assumed)*. *Extends FR-10.*

### When an idle link expires

- CR-14: Before its first visit, an idle link's idle deadline is its creation time plus `idleExpiryDays` × 24 hours. *Extends FR-28.*
- CR-15: Each visit moves the idle deadline to the time of that visit plus `idleExpiryDays` × 24 hours. *Extends FR-26 and FR-37.*
- CR-16: Visits may be stored late or out of order, by one or several instances. An earlier visit never moves the idle deadline back. *Extends NFR-19.*
- CR-17: An idle link stays active until its stop time and is expired from that moment. During the grace period it still redirects, and such a visit restarts the period like any other, provided it is stored before the stop time. Otherwise CR-21 applies: a visit in the last moments of the grace period may not count. *Extends FR-26 and FR-28.*
- CR-18: The grace period is the same for all idle links. It is configurable without rebuilding, and defaults to 10 minutes. An invalid value stops the service at startup with a message that names the setting. *Extends NFR-28.*
- CR-19: If an idle link also has an `expiresAt`, it expires at whichever comes first. A visit never extends it past `expiresAt`, and the grace period does not apply to `expiresAt`. *Preserves FR-7 and FR-28.*
- CR-20: An idle link that has expired stays expired. A later visit gets 410, records no click and does not restart the period. *Extends FR-28; preserves FR-37.*
- CR-21: A visit that happened before the stop time but is stored after it does not make the link active again. *Extends FR-28; protects FR-10 and FR-11, because a new link for the same URL may already exist.*
- CR-22: A link that expired through lack of use behaves like any other expired link:
  - its redirect returns the same 410 problem type
  - its alias or code is never released
  - it never matches the duplicate check
  - its details and statistics stay available to its owner
  - it can still be deleted, and `deleted` takes precedence.

  *Extends FR-6, FR-11, FR-28, FR-32, FR-33 and FR-49 to the new kind of expiry.*

### Showing idle expiry

- CR-23: The details of an idle link show its `idleExpiryDays` and the time at which it will expire if it is not visited again. That time is the idle deadline, or `expiresAt` if that is earlier, and never includes the grace period. *Extends FR-31.*
- CR-24: `expiresAt` keeps its meaning, the fixed expiry. It is not changed by visits, and is `null` for an idle link that has no fixed expiry. *Preserves FR-1, FR-7 and FR-31.*
- CR-25: `status` in the details agrees with the redirect. It is `active` until the stop time, including during the grace period, and `expired` from then on. *Extends FR-32.*
- CR-26: The 200 and 201 responses to a create request show the two CR-23 values if the link they return is an idle link *(assumed)*. *Extends FR-1 and FR-10.*
- CR-27: For a link without idle expiry, the create and details responses have exactly the fields they have in 1.0 *(assumed)*. *Preserves FR-1 and FR-31.*

### Reliability of idle expiry

- CR-28: A redirect of an idle link never waits for a write. It still returns 302 when storing visits or clicks is slow or failing, provided the link itself can be read. *Preserves NFR-12.*
- CR-29: A visit restarts the idle period even if its click event is dropped because the queue is full, because its batch failed to insert, or because recording the click failed. *Extends FR-39 and NFR-14, whose click handling is unchanged.*
- CR-30: If visits cannot be stored for less than the grace period, and the instance keeps running, no link expires early as a result. The visits are stored once storage works again. *Extends NFR-12 and NFR-14.*
- CR-31: On graceful shutdown, visits not yet stored are written before exit, within the existing drain limit. *Extends NFR-13.*
- CR-32: An instance crash loses at most the visits that this instance had not yet stored. Links, settings and visits already stored are unaffected, and any later visit before the stop time restarts the period in full. *Extends the baseline assumption that a crash loses clicks in memory.*
- CR-33: In normal operation, the effect of a visit appears in the link details within 5 seconds *(target assumed)*. *Extends NFR-23.*
- CR-34: Visits served by any instance count for the link on every instance once stored. *Extends NFR-19.*
- CR-35: Redirects of idle links meet the existing latency targets: p95 of at most 50 ms and p99 of at most 100 ms, at 500 redirects per second with one million links. *Preserves NFR-20.*
- CR-36: Idle expiry stores and logs no new data about visitors beyond the time of a link's latest visit. *Preserves NFR-9, NFR-10 and NFR-25.*

### Upgrading

- CR-37: The upgrade from a 1.0 database that holds links, clicks and idempotency records happens at startup and needs no manual data step. It uses new migrations only; released ones are not edited. *Preserves NFR-18 and the schema constraint.*
- CR-38: The upgrade succeeds with default settings on a database with one million links and one million clicks *(size assumed, matching NFR-20 and NFR-22)*. *Extends NFR-20's data size to upgrades.*
- CR-39: Version 1.0 instances keep serving creates, redirects, details, deletions and statistics correctly, by 1.0's rules, against the upgraded database during a rolling deployment. *Preserves NFR-19.*
- CR-40: Links that 1.0 instances create after the database is upgraded also follow CR-1 to CR-3 once all instances run 1.1. *Extends CR-4 to the deployment period.*

### Encoded slashes

- CR-41: A path that the request firewall rejects still gets 400 with problem type `malformed-request`. That includes an encoded slash (`/a%2Fb`), backslash (`%5C`), full stop (`%2E`) or null character (`%00`). The firewall's settings do not change. *Preserves FR-54 and current behaviour.*
- CR-42: A value that cannot be a code, in a request that the server and its firewall accept, still gets 404. *Preserves FR-27 and FR-35.*
- CR-43: The API contract and the README state both rules without contradiction, and the contract lists the 400 response for each operation that has a code in its path. *Changes the documentation of FR-27, FR-35 and FR-56 only.*

### Tests and documentation

- CR-44: A named regression test reproduces the reported fragment bug. It fails on the released version and passes with the fix. *Extends NFR-31.*
- CR-45: Automated tests upgrade a populated 1.0 database and check CR-4, CR-5, CR-10 and CR-12 on it. *Extends NFR-30.*
- CR-46: Every CR with testable service behaviour, and every new threat mitigation, is covered by at least one test that names its id. `mvn verify` passes. *Extends NFR-30 and NFR-31.*
- CR-47: The load tests are run, and the test report gives the measured redirect p95 and p99 against the NFR-20 targets, before and after idle expiry was added. The "after" run includes redirects of idle links. If a "before" figure cannot be measured, the report says why. *Extends NFR-20.*
- CR-48: The API contract and the published OpenAPI document describe `idleExpiryDays`, the new response fields, the new meaning of `expired` and the fragment rule. The automated contract check still passes. *Extends FR-56 and NFR-32.*
- CR-49: The README describes the fragment rule, idle expiry and the grace-period setting. Its example requests work against `docker compose up`. *Extends NFR-29.*
- CR-50: The operations guide explains:
  - that a link in use can expire early if visits cannot be stored for longer than the grace period, and how to recognise this
  - what a crash can lose
  - how to choose the grace period, and the effect of changing it
  - the new migrations and the order of a rolling upgrade.

  *Extends NFR-28 and the accepted loss described in the baseline.*

## Unchanged behaviour

Existing clients rely on the following, and it must stay:

- **Operations:** the five operations, their paths, required inputs, success statuses and existing fields. Clients need to send nothing new.
- **Existing links:** codes, aliases, destinations, expiry and ownership. Codes are never reused (FR-6).
- **Redirects:** 302 with the URL exactly as submitted, `Cache-Control: no-store`, 404 for unknown codes, and 410 for expired or deleted links (FR-26 to FR-30).
- **Fixed expiry:** `expiresAt` and the configured default expiry work as before, to the moment and without a grace period (FR-7 to FR-9).
- **Duplicate rule:** apart from the fragment, the comparison is the same. It is still limited to active links without an alias that belong to the same key (FR-10, FR-11).
- **Idempotency:** scope, retention, 409 and 422 behave as before. A replay returns the original response even if the link has since expired (FR-17 to FR-20).
- **Clicks and statistics:** what is recorded, what may be dropped, how drops are counted, and every figure in the statistics (FR-37 to FR-49). `HEAD` records no click.
- **Security and privacy:** API-key checks, identical 404s for other keys' links, rate limits, and the personal data that is never stored or logged (FR-36, FR-50 to FR-53, NFR-1 to NFR-11).
- **Errors:** existing problem types and their meanings (FR-54).
- **Operation:** existing settings and defaults, metrics, health checks and `docker compose up` (NFR-7, NFR-15, NFR-24, NFR-28, NFR-29).

Two existing test methods assert the behaviour that CR-1 removes, so the bug fix must change them: `CreateLinkTest.returnsDuplicate` and the fragment cases in `UrlPolicyTest.normalizes`. This does not conflict with CR-7, which covers only the refactoring step.

## Assumptions

- **A visit is what counts as a click.** `HEAD` requests, 404, 410 and 429 responses, detail and statistics requests, and create requests that return an existing link do not restart the idle period. Automated `GET` requests do, because the baseline counts them as clicks.
- **A day is 24 hours**, not a calendar day, so the deadline does not depend on a time zone.
- **An empty fragment counts as a difference.** `https://example.com/a#` and `https://example.com/a` get different links.
- **Past mix-ups are not repaired.** Someone who received the wrong link from 1.0 must shorten the URL again. An idempotent retry of that request still replays the old response until its record expires.
- **The default expiry also applies to idle links.** If one is configured and the request has no `expiresAt`, the link expires at whichever comes first.
- **An idle period longer than the time to `expiresAt` is accepted.** The fixed expiry then decides.
- **Whole numbers are judged by value.** `30.0` is accepted as 30, as JSON Schema's `integer` type does. The string `"30"` is rejected.
- **`idleExpiryDays` was ignored before.** Version 1.0 ignores unknown fields, so a client that already sends this one will now see it take effect or be validated.
- **The displayed deadline can be in the past while the link is active**, during the grace period. The documentation explains this.
- **Field names for the deadline are chosen in the contract.** The request names only `idleExpiryDays`.
- **Idle expiry is reliable only once all instances run 1.1.** Instances on 1.0 ignore `idleExpiryDays` and do not restart idle periods. Clients should start using it after the deployment is complete.
- **Instances have roughly synchronized clocks**, with differences well below the grace period.
- **The grace period is read at startup** and applies to every idle link, including existing ones. All instances should have the same value.

## Open questions

Each question has a working assumption, so none blocks design or implementation.

1. **What should happen when a duplicate request has a different `idleExpiryDays`?** Assumed: the existing link is returned unchanged, as the baseline does for a different `expiresAt`. A client that asked for no idle expiry may therefore receive a link that has one. Creating a separate link instead would avoid this, but would break the rule that the same URL returns the existing link.
2. **Should create responses also show the idle setting and deadline?** Assumed: yes, for idle links only. The request asks for this only in the details, but without it a client could not see the outcome of question 1 in the response.
3. **Should responses for other links show the new fields as `null`?** Assumed: no, they are left out, so that existing clients receive exactly what they receive today. The cost is a small inconsistency with `expiresAt`, which is shown as `null`.
4. **Should a `HEAD` request keep a link alive?** Assumed: no, so that a link checker does not keep unused links active. A client that only ever sends `HEAD` will see the link expire.
5. **Should previews and bots keep a link alive?** Assumed: yes, because the service cannot reliably tell them from people. Regularly crawled links may never expire.
6. **What if an operator raises the grace period?** Assumed: links that expired within the added time may work again, because the setting applies to all idle links. This is the one exception to CR-20 and is documented for operators. Preventing it would mean recording each expiry permanently.
7. **How large are the databases that must be upgraded?** Assumed: up to one million links and one million clicks with default settings. Larger ones may need a longer database timeout during the upgrade, as the operations guide already advises.
8. **Should owners be warned before a link expires through lack of use?** Assumed: no. They can read the deadline in the link details.

## Out of scope

- Durable click delivery, such as an outbox, in place of the in-memory queue.
- A guarantee against early expiry when visits cannot be stored for longer than the grace period, or are lost in a crash.
- Tracking between instances of each other's state or of what the others have stored.
- A global counter for multi-region operation.
- Adding, changing or removing `idleExpiryDays` or `expiresAt` on an existing link, and reviving expired links.
- A configurable default for `idleExpiryDays`, or a grace period per link.
- Private links, a UI and key management.
- Repairing or merging links that 1.0 returned for the wrong fragment.
- Changing the 400 response for encoded slashes.
- Tidying code that these changes do not need to touch.