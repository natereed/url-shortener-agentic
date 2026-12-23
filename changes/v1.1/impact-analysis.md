# Impact analysis: URL shortener 1.1

Requirements are cited as CR-n, from the 1.1 change request. Paths are relative to the baseline folder. New files and types have no line number.

**Summary**

- **Bug fix:** needs no migration. The stored hash keeps its 1.0 meaning, and the duplicate check also compares the fragment of the stored `url`.
- **Refactor:** one class in `links` decides a link's state.
- **Idle expiry:** adds two small tables in one migration (V5) and leaves the `links` table's columns alone. Visits go through their own in-memory log and writer, separate from the click queue.
- **Two points need acceptance** at review. Both are explained under [Limits of the design](#limits-of-the-design):
  - With several instances, a 410 can come about a second after the idle deadline.
  - An instance cut off from the database for over 10 minutes is treated as crashed.

## Root cause

### How it happens

Example: a key shortens `https://example.com/app#a`, then `https://example.com/app#b`.

1. The controller turns the body into a command and calls the service (`service/src/main/java/com/example/shortener/api/LinkController.java:108`).
2. `UrlPolicy.check` finds the first `#` (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:86`) and cuts the URL there (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:87`). Both URLs normalize to `https://example.com/app`.
3. `LinkService` hashes only that text (`service/src/main/java/com/example/shortener/links/LinkService.java:136`), so both requests have the same hash.
4. The first request finds no duplicate. It inserts a row with the full URL in `url` and the fragment-less hash (`service/src/main/java/com/example/shortener/links/LinkService.java:168`).
5. The second request takes the same lock (`service/src/main/java/com/example/shortener/links/LinkService.java:143`) and looks for an active link with the same hash (`service/src/main/java/com/example/shortener/links/LinkService.java:144`). The query compares the owner and hash, never `url` (`service/src/main/java/com/example/shortener/links/LinkRepository.java:42`).
6. It finds the `#a` link and returns it with 200 (`service/src/main/java/com/example/shortener/links/LinkService.java:152`). The caller now has a short URL to `#a`.
7. If the request had an `Idempotency-Key`, this response is stored for replay (`service/src/main/java/com/example/shortener/links/LinkService.java:154`).

The code does what FR-16 says (`requirements.md:38`). Open question 2 predicted the result (`requirements.md:194`), so the requirement changes with the code. The redirect is not at fault: it sends the stored URL unchanged (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:104`).

### What is already wrong in stored data

| Data | State | Action |
|---|---|---|
| `links` rows | **Correct.** Each has the exact submitted `url`, including its fragment, and the hash of the rest | None. This is what makes CR-5 possible without a backfill |
| Links that should exist | **Missing.** The rejected URL was not stored, and only created links are logged (`service/src/main/java/com/example/shortener/links/LinkService.java:103`) | Cannot be repaired. The user shortens the URL again |
| `idempotency_keys` | Some records hold a 200 with the wrong link, for 24 hours by default (`service/src/main/resources/application.yaml:11`) | Keep replaying them, as CR-15 and FR-17 require |
| `click_events` | Clicks meant for `#b` are counted on the `#a` link | Cannot be told apart. Left alone (CR-7) |

## Impacted components

### Code

| Component | Change | Requirements |
|---|---|---|
| `UrlPolicy` | `ValidUrl` (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:38`) also carries the fragment | CR-1 to CR-4 |
| `LinkRepository`, duplicate check | The query (`service/src/main/java/com/example/shortener/links/LinkRepository.java:39`) also compares the fragment, and loses its own expiry rule (`service/src/main/java/com/example/shortener/links/LinkRepository.java:44`) | CR-1 to CR-6, CR-9, CR-21 |
| `LinkRepository`, reads | The two lookups (`service/src/main/java/com/example/shortener/links/LinkRepository.java:24`, `service/src/main/java/com/example/shortener/links/LinkRepository.java:31`) also read the idle setting | CR-16, CR-23 |
| `Link` | `status` (`service/src/main/java/com/example/shortener/links/Link.java:11`) moves to the new owner of the rule. The record gains idle data | CR-9, CR-16, CR-25 |
| `LinkService` | Creates store the idle setting. Validation (`service/src/main/java/com/example/shortener/links/LinkService.java:213`) covers the new field. Redirect and details lookups (`service/src/main/java/com/example/shortener/links/LinkService.java:174`, `service/src/main/java/com/example/shortener/links/LinkService.java:179`) return a decided state | CR-9 to CR-13, CR-16 to CR-25 |
| `CreateLinkCommand` | New value. The fingerprint (`service/src/main/java/com/example/shortener/links/CreateLinkCommand.java:18`) includes it only when present | CR-14, CR-15 |
| `RedirectController` | Its own state check (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:95`) becomes one call that decides and records the visit | CR-9, CR-16 to CR-20, CR-27 |
| `CreateLinkRequest` | Reads and documents `idleExpiryDays` (`service/src/main/java/com/example/shortener/api/CreateLinkRequest.java:48`). `value` marks every non-string as wrong (`service/src/main/java/com/example/shortener/api/CreateLinkRequest.java:56`), so numbers need their own reader | CR-11 to CR-13 |
| `LinkDetailsResponse` | Two optional fields, left out for links without idle expiry. It stops calling `link.status` (`service/src/main/java/com/example/shortener/api/LinkDetailsResponse.java:25`) | CR-9, CR-23 to CR-25 |
| `ShortenerProperties`, `application.yaml` | New `shortener.visits` group next to `clicks` (`service/src/main/java/com/example/shortener/config/ShortenerProperties.java:23`, `service/src/main/resources/application.yaml:19`) | CR-26, CR-32, CR-34 |
| New in `links`: `LinkStates`, `VisitLog`, `VisitWriter`, `VisitRepository` | See [Design](#design) | CR-9, CR-16 to CR-33 |
| Version number | `service/pom.xml:15`, `service/Dockerfile:7`, `service/Dockerfile:18`, `service/src/main/java/com/example/shortener/api/OpenApiConfig.java:46`, `docs/README.md:58`, `openapi.yaml:4`. The Dockerfile names the jar, so these must change together | CR-44, CR-48 |

### API operations

| Operation | Change | Requirements |
|---|---|---|
| `POST /api/v1/links` | Fragment comparison (`openapi.yaml:60`), new optional field (`openapi.yaml:637`). The response keeps its five fields | CR-1 to CR-15, CR-44 |
| `GET /api/v1/links/{code}` | Two optional fields (`openapi.yaml:726`). The description of `expired` (`openapi.yaml:743`) widens | CR-23 to CR-26, CR-44 |
| `GET /{code}` | 410 after idle expiry. The encoded-slash 400 is documented | CR-16 to CR-20, CR-46, CR-47 |
| `expiresAt` in responses | Only its description changes: `null` no longer means "never expires" (`openapi.yaml:722`, `service/src/main/java/com/example/shortener/api/LinkResponse.java:32`) | CR-44 |
| `code` path parameter | "Gets 404, not 400" is wrong for encoded slashes (`openapi.yaml:546`, `service/src/main/java/com/example/shortener/api/CodeParameter.java:16`). The general section already allows 400 for invalid requests (`openapi.yaml:25`) | CR-46 |

### Database and configuration

| Object | Effect |
|---|---|
| `links` (`service/src/main/resources/db/migration/V2__create_links.sql:5`) | No column, constraint or row changes. A new table refers to it |
| `links_dedupe_idx` (`service/src/main/resources/db/migration/V2__create_links.sql:21`) | Unchanged and still used. It now narrows the search instead of deciding it |
| `link_idle_expiry`, `visit_writers` | New, in V5 (CR-16 to CR-33) |
| `idempotency_keys` (`service/src/main/resources/db/migration/V3__create_idempotency_keys.sql:1`) | Schema unchanged. The fingerprint must stay compatible (CR-15) |
| Existing settings | Unchanged. `spring.lifecycle.timeout-per-shutdown-phase` (`service/src/main/resources/application.yaml:71`) and the 75 s stop period (`service/compose.yaml:34`) limit the new shutdown step |

### Tests and documents

| File | Change |
|---|---|
| `CreateLinkTest.returnsDuplicate` (`service/src/test/java/com/example/shortener/links/CreateLinkTest.java:121`) | Must change: it expects `#a` and `#b` to match |
| `UrlPolicyTest.normalizes` (`service/src/test/java/com/example/shortener/links/UrlPolicyTest.java:32`) | **The three fragment rows can stay**, although the change request expects them to change. In this design `normalized` remains the fragment-less hash input. Its display name changes and a fragment check is added |
| `DetailsAndDeleteTest.showsDetails` (`service/src/test/java/com/example/shortener/links/DetailsAndDeleteTest.java:29`) | Unchanged. It guards the 1.0 details fields |
| `TraceabilityTest` (`service/src/test/java/com/example/shortener/TraceabilityTest.java:25`) | Knows only FR and M ids. It must also require CR ids and the risks below (CR-42) |
| `OpenApiExportTest` (`service/src/test/java/com/example/shortener/OpenApiExportTest.java:73`) | Covers the new nullable field. Its contract copy, `service/src/test/resources/contract/openapi.yaml:60`, must change together with `openapi.yaml` |
| `LoadTest` (`service/src/test/java/com/example/shortener/LoadTest.java:43`) | Add idle links (CR-35, CR-43) |
| `TestProperties` (`service/src/test/java/com/example/shortener/TestProperties.java:34`) | Calls the properties constructor, so it needs the new group |
| `docs/README.md` | Fragment rule (`docs/README.md:228`), create fields (`docs/README.md:222`), retries (`docs/README.md:236`), status (`docs/README.md:265`), redirects (`docs/README.md:378`), errors (`docs/README.md:413`) |
| `docs/operations.md` | Migrations (`docs/operations.md:174`), loss table (`docs/operations.md:246`), restore steps (`docs/operations.md:161`), shutdown (`docs/operations.md:25`) |
| `service/README.md` | Examples and shutdown text (`service/README.md:78`) |

### Related, but not affected

- **Click queue, writer and store.** Idle expiry must not depend on them, because they drop clicks (`service/src/main/java/com/example/shortener/analytics/QueueingClickRecorder.java:31`, `service/src/main/java/com/example/shortener/analytics/ClickWriter.java:113`).
- **Statistics.** They look the link up in any state (`service/src/main/java/com/example/shortener/analytics/StatsService.java:55`), so CR-22 needs only a test.
- **Delete.** It does not check state (`service/src/main/java/com/example/shortener/links/LinkRepository.java:75`), so owners can delete an expired idle link.
- **Security firewall.** It deliberately blocks `%2F` (`service/src/main/java/com/example/shortener/security/SecurityConfig.java:71`). CR-47 keeps that, and `service/src/test/java/com/example/shortener/ErrorsAndOperationsTest.java:70` already tests it.
- **Codes, aliases, authentication, rate limits and the idempotency cleanup.** No change.

### Where the code differs from the architecture document

- **Create limit.** The code allows 10 concurrent creates (`service/src/main/resources/application.yaml:18`), with a wait before the transaction (`service/src/main/java/com/example/shortener/links/LinkService.java:95`). The create flow and defaults table (`architecture.md:77`) omit it. The time used to judge expiry is taken before that wait (`service/src/main/java/com/example/shortener/links/LinkService.java:91`).
- **Statistics limit.** The code also allows only 2 requests per key (`service/src/main/resources/application.yaml:33`). The document mentions only the total of four (`architecture.md:233`).
- **Malformed codes.** The document says they get 404 (`architecture.md:218`). The firewall answers 400 to encoded slashes before any controller runs.
- **Dependencies.** `redirects` also imports from `api` and `security` (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:3`, `service/src/main/java/com/example/shortener/redirects/RedirectController.java:8`). The rules list only `links` (`architecture.md:34`).
- **State rule.** The document does not say that the rule exists twice, in `Link.status` and in SQL.

## Data flows

| Flow | Before | After |
|---|---|---|
| **Create** | Validate, take a permit, check idempotency, lock on owner and hash, find an active row by hash, insert | Same order and **same lock id**. The search also compares the fragment, and `LinkStates` decides whether each candidate is active. A link with `idleExpiryDays` also gets a `link_idle_expiry` row in the same transaction |
| **Redirect** | One `SELECT`, check the state, queue the click, 302 | One `SELECT` that also reads the idle data. `LinkStates` decides and, for `GET`, records the visit in memory in one step. Then the click is queued as before, and 302 is sent. No write is waited for |
| **Click writing** | Queue, batches, up to three attempts, then drop | Unchanged |
| **Visit writing** | Does not exist | Every second, `VisitWriter` stores the latest visit per link and retries until it succeeds |
| **Details** | `SELECT` by owner, state computed in the response class (`service/src/main/java/com/example/shortener/api/LinkController.java:130`) | `SELECT` with idle data. `LinkStates` returns the state and `idleExpiresAt` together, including this instance's unstored visits |

## Compatibility

### Existing clients

- Requests without `idleExpiryDays` behave as in 1.0, apart from the fragment fix.
- Clients that relied on `#a` and `#b` sharing a link now get 201 and a new code. This is the requested change.
- Details of links without idle expiry have exactly the 1.0 fields. Idle links add two fields. The create response does not change.
- 1.0 ignores unknown fields (`service/src/main/java/com/example/shortener/api/CreateLinkRequest.java:15`). A client that already sends `idleExpiryDays` will find that it takes effect.

### Existing rows

- **Links:** none is rewritten (CR-7). A link without a `link_idle_expiry` row has no idle period (CR-39).
- **Duplicates:** the stored `url` holds the fragment, so CR-5 works for every 1.0 row.
- **Idempotency:** a body without `idleExpiryDays` gives the same six-value fingerprint as in 1.0, so old records replay (CR-15).

### Old and new instances together

| Situation | Result |
|---|---|
| 1.0 creates a link after the upgrade | Same columns and hash as before, so 1.1 compares it correctly (CR-6) |
| 1.0 and 1.1 create the same URL at once | Both use the same lock id (`service/src/main/java/com/example/shortener/links/LinkRepository.java:88`), so one link results (CR-8) |
| 1.0 receives a different fragment | It still shows the bug until it is replaced |
| 1.0 redirects an idle link | It ignores idle expiry and records no visit. Clients should use `idleExpiryDays` only once every instance runs 1.1 |
| 1.0 receives a create with `idleExpiryDays` | It creates a link without idle expiry. A retry of the same `Idempotency-Key` on 1.1 gets 422 |
| 1.0 restarts on the upgraded database | Flyway by default ignores applied migrations newer than the ones it knows. This must be confirmed by a test (R-9) |

## Design

### Bug fix: compare the fragment next to the existing hash

- `UrlPolicy` returns the normalized URL as today, plus the fragment including its `#`, or an empty string. `a#` and `a` therefore differ.
- The duplicate query keeps the owner and hash conditions, and adds a comparison with everything from the first `#` in the stored `url`.
- The hash, the lock id and the index stay the same. Different fragments of one URL wait for each other briefly but get separate links.

| Alternative | Why not |
|---|---|
| Put the fragment in the hash | 1.0 rows would need a backfill, and rows that 1.0 writes later would be missed (CR-6). The lock ids would differ between versions (CR-8), and a rollback would create duplicates |
| New hash column, generated by the database | Rewrites `links` under an exclusive lock, which blocks redirects (CR-37, CR-38) |
| New hash column, filled by the application | 1.0 instances would leave it empty, so the old comparison would still be needed |
| Extra index that includes the fragment | Not needed yet. A plain build blocks 1.0 writes, and a concurrent build needs special Flyway handling. It can follow if R-1 becomes real |

### Refactor: `LinkStates` owns the rule

- `LinkStates` takes a link and a time, and returns active, expired or deleted. `Link.status` and the expiry condition in SQL are removed.
- Redirects, details and the duplicate check all call it. The repository returns duplicate candidates in id order and in pages, and the service picks the first active one. This keeps 1.0's choice of the oldest link.
- The query keeps `NOT custom_alias AND deleted_at IS NULL`, because PostgreSQL needs both to use the partial index. This only narrows the rows. `LinkStates` still decides.
- 1.0 already visits the same rows to check `expires_at`, so the extra cost is transferring expired candidates.

| Alternative | Why not |
|---|---|
| A database function or view as the owner | It cannot see visits held in memory (CR-28), and 1.0 instances would not use it |
| One class that holds the rule in both Java and SQL | Still two versions of the rule, which can drift apart |

### Enhancement: idle expiry

#### Storage (V5)

- **`link_idle_expiry`:** `link_id` (primary key, foreign key to `links`), `idle_expiry_days` (1 to 365) and `last_used_at`, which starts as the creation time.
- **`visit_writers`:** one row per running instance, with `instance_id` and `stored_through`.

Both tables start empty, so V5 takes the same time for any amount of data (CR-37). The foreign key briefly blocks creates and deletes on `links`, but not redirects. V5 sets a one-second lock timeout. If it cannot get the lock, nothing is applied, the new instance exits and can be restarted, and 1.0 keeps serving.

Separate tables are better than new columns on `links`. Adding columns needs a lock that also blocks redirects, and each visit would rewrite a row holding up to 2 KB of URL.

#### The rule

The idle deadline is `last_used_at`, or a later visit held by this instance, plus `idle_expiry_days` × 24 hours. An idle link ends at the earlier of that and `expires_at`. A deleted link is always `deleted`.

#### Recording visits

- `VisitLog` keeps the latest visit per idle link in memory. It never drops entries and does not use the click queue (CR-29).
- Checking the state and recording the visit happen under one short lock, with one time. The controller calls it only for `GET` requests that lead to 302 (CR-20).
- `VisitWriter` stores the entries every second on its own thread, sorted by link id to avoid deadlocks. It only ever moves `last_used_at` forward, and it retries without limit.
- Entries stay readable for a while after they are stored, so a request that read the old row still sees them.

#### Agreement between instances

An instance cannot see visits that another one has not stored yet (CR-30, CR-31). `stored_through` closes that gap:

1. In the transaction that stores its visits, each instance also sets its `stored_through`. This means "all my visits before this time are stored". The time is chosen under the same lock that records visits, so none can slip in behind it.
2. The redirect's `SELECT` also reads the lowest `stored_through` of the other instances, in the same snapshot as the link.
3. If the stored deadline is still ahead, the link is active, whatever the others hold.
4. If the deadline has passed and every other instance has stored its visits up to it, the link is **expired for certain**.
5. If the deadline has passed but another instance is behind, that instance may hold a visit that keeps the link alive. The link stays **active for now**.

Further rules:

- **Visits during "active for now"** are provisional. The writer keeps them until step 4 can be decided. It stores them if the link turns out to be alive, and discards them if it had expired. Its own `stored_through` does not pass an unresolved visit.
- **A 410 is sent only when expiry is certain,** so a link never goes from 410 back to 302 (CR-19).
- **The deadline is compared with a time taken before the read.** If it passes during the read, the link is read again. An instance registers its row before it accepts requests, so it cannot hold an earlier visit that the read missed.

#### Start, stop and crash

- **Start:** the writer registers before the web server opens. It must also survive a stop and restart, as `ClickWriter` does (`service/src/test/java/com/example/shortener/analytics/ClickWriterTest.java:177`).
- **Stop:** after the web server stops and before `ClickWriter` does, it stores everything and removes its row (CR-32). Its limit is 5 s, so the total is 35 + 5 + 30 = 70 s, within the 75 s stop period.
- **Crash:** the row stays behind. When another instance has seen it unchanged for 10 minutes, while its own writes worked throughout, it removes the row. If the removed instance was in fact alive, it registers again and discards visits to links whose stored deadline has already passed.

#### New settings

| Setting | Default |
|---|---|
| `shortener.visits.flush-interval` | 1 s |
| `shortener.visits.drain-limit` | 5 s |
| `shortener.visits.silent-instance-limit` | 10 min |

New metrics show the number of unstored visits, the age of the oldest one, failed writes and discarded visits. Existing metrics do not change.

#### What can be lost (CR-34)

- **Crash or forced stop:** visits since the last successful write, normally about one second's worth. During a write outage, it is everything since the outage began.
- **Dropped clicks, slow writes, graceful stop within the limit:** nothing.

#### API

- **Validation:** `idleExpiryDays` must be a JSON number with a whole value from 1 to 365. `30.0` is accepted. Very large exponents are rejected without expanding them.
- **Fingerprint:** the value is added only if present, in one spelling, so `30` and `30.0` are the same body.
- **`idleExpiresAt`** is the earlier of the idle deadline and `expiresAt`. For an expired or deleted link, it is the last calculated time.

#### Alternatives

| Alternative | Why not |
|---|---|
| Use the latest row in `click_events` | Dropped clicks would expire links that are in use (CR-29) |
| Update `last_used_at` in the click batch | Fails and is dropped together with the clicks |
| Write the visit during the redirect | The redirect would wait for a write (CR-27) |
| Wait a fixed time after each deadline | Always late (CR-16), and still wrong when a write takes longer (CR-30) |
| Redis or messages between instances | A new component to run, with the same questions when it fails |
| A job that marks links as expired | Late by the job's interval, and it cannot see unstored visits either |

#### Limits of the design

CR-16 (410 from the exact deadline), CR-27 (never wait for a write) and CR-28 (never expire a visited link) cannot all hold exactly while one instance has visits that another cannot see. This design gives up a little of CR-16:

- **Several instances, normal operation:** an unused link may still redirect for about a second after its deadline.
- **Another instance cannot store visits:** links whose deadline passes meanwhile stay active until it can. After a crash, this lasts about 10 minutes.
- **One instance alone:** exact.

CR-28 has one remaining gap. If an instance loses the database for over 10 minutes while others keep it, it is treated as crashed, and its unstored visits may be discarded. It could not have served redirects in that time.

### Encoded slashes

Only documentation changes (CR-46, CR-47). `followLink`, `getLink` and `deleteLink` get a documented 400, and the existing 400 of `getLinkStats` also covers `malformed-request`. The text of the `code` parameter is corrected in both contract copies and in the annotations.

## Risks

Tests name these as `v1.1 R-n`, because the threat model already uses R-1 to R-11 (`service/test-report.md:86`).

- R-1: Many links to one URL with different fragments make each duplicate check slower, because they share a hash. Mitigation: the fragment is compared in SQL and only matches are returned. Test: with 10,000 fragments of one URL, a create still meets the 200 ms target of NFR-21.
- R-2: Links created by 1.0 are missed or matched wrongly. Mitigation: hash and lock id do not change. Test: rows inserted with 1.0's exact statement, before and after V5, satisfy CR-1 to CR-5.
- R-3: The refactor changes which link a duplicate request returns. Mitigation: candidates stay in id order. Test: with expired and deleted candidates and two active ones, the oldest active link is returned.
- R-4: The state rule is written a second time later. Mitigation: a source check. Test: outside `LinkStates`, no main code compares an expiry or idle time with the current time, apart from idempotency records and the validation of a new `expiresAt`.
- R-5: A link in use expires because another instance has not stored a visit. Mitigation: `stored_through`. Test: block the first instance's visit writes, visit through it, let the old deadline pass, then check that redirect, details and duplicate check on the second instance still treat the link as active.
- R-6: An expired link becomes active again through a late or provisional visit. Mitigation: 410 only when expiry is certain, and provisional visits are checked before they are stored. Test: after the first 410, no order of late writes from two instances gives a 302.
- R-7: A crashed instance keeps links from expiring. Mitigation: its row is removed after the silent-instance limit. Test: with a short limit and a leftover row, a link past its deadline gets 410 after the limit, and not before.
- R-8: A visit is lost between the check, the write and the read. Mitigation: one lock for deciding and recording, and entries kept after storing. Test: concurrent visits, writes and reads around a deadline never return 410 for a visited link.
- R-9: 1.0 does not start on the upgraded database, which would block a rollback or restart. Mitigation: V5 only adds tables. Test: Flyway with only V1 to V4 validates and migrates a V5 database without error. The release check also starts the real 1.0 image on it.
- R-10: V5 blocks running 1.0 instances. Mitigation: empty tables and a one-second lock timeout. Test: redirects succeed while V5 waits behind an open write transaction on `links`. V5 then fails cleanly and succeeds when repeated.
- R-11: The fingerprint changes, so 1.0 retries get 422. Mitigation: the new value is added only when present. Test: a stored fingerprint, computed by 1.0 and fixed in the test, replays its response for the same body and for one with `"idleExpiryDays": null`.
- R-12: The extra read or the visit writes slow redirects. Mitigation: a primary-key lookup and one batch per second. Test: the load test meets CR-35 when every link is an idle link.
- R-13: Unstored visits fill the memory during a long write outage. Mitigation: one small entry per link, with a metric for alerts. Test: 100,000 visits to 1,000 links leave 1,000 entries.
- R-14: Shutdown takes longer than the container allows. Mitigation: a 5 s limit before the click writer's 30 s. Test: with writes blocked, both writers stop within their limits, and the defaults add up to at most 75 s.
- R-15: Odd numbers get past validation or use a lot of processing time. Mitigation: check the range before any conversion. Test: `0`, `366`, `-1`, `30.5`, `1e999`, `1e999999999`, `true`, `"30"` and `[]` get 400 naming the field. `1`, `365` and `30.0` get 201.
- R-16: The new fields reach clients that did not ask for them, or visitors. Mitigation: they are left out unless set, and appear only in details. Test: create, details without idle expiry, 404 and 410 have exactly the 1.0 fields.
- R-17: After a rollback or restore, `last_used_at` is out of date and links in use expire at once. Mitigation: a documented statement to run before 1.1 starts again. Test: run the statement on such data. Links that were alive at the rollback are active, and those that had expired stay expired.

## Rollback

There are no down migrations (`docs/operations.md:181`), and none is needed: V5 stays in place and 1.0 ignores it. Take a backup before upgrading anyway. Restoring it loses everything written since, so it is only for damaged data.

| After | How to go back | Effect |
|---|---|---|
| Bug fix | Deploy 1.0. No database step | The bug returns. Links made by the fix keep working. A 1.0 duplicate request gets the oldest active link for that URL, whatever its fragment |
| Refactor | Deploy the bug-fix build. No database step | None |
| V5 applied, no idle links yet | Deploy 1.0 or an earlier build. Leave the tables and Flyway's history alone | None |
| Idle links in use | Stop 1.1 gracefully and deploy 1.0 | Idle expiry is suspended: idle links without a fixed expiry, **including expired ones, redirect again**. Settings are kept. Retries of creates that had `idleExpiryDays` get 422 |

**Returning to 1.1 after such a rollback.** 1.0 stored no visits, so first stop every instance and restart the idle period of links that were alive at the rollback:

```sql
UPDATE link_idle_expiry
SET last_used_at = now()
WHERE last_used_at + idle_expiry_days * interval '24 hours' > '<time of the rollback>';
```

The same applies after restoring a backup, using the backup's time. In that case, also empty `visit_writers` while all instances are stopped.

**Removing the feature for good** takes a new migration that drops both tables, once no 1.1 instance runs.

## Task breakdown

### Bugfix

- T-1: Add a regression test for the reported bug, and record that it fails on the 1.0 code. Covers CR-40. No dependencies.
- T-2: Return the fragment from `UrlPolicy` and compare it in the duplicate query. Update `CreateLinkTest.returnsDuplicate` and the name of `UrlPolicyTest.normalizes`. Covers CR-1 to CR-4; depends on T-1.
- T-3: Test links written by 1.0's statement, concurrent creates across two instances, and many fragments. Covers CR-5, CR-6, CR-8, R-1, R-2; depends on T-2.

### Refactor

- T-4: Add `LinkStates` and use it for redirects, details and the duplicate check. Remove `Link.status` and the SQL rule. Existing tests stay unedited. Covers CR-9, CR-10; depends on T-3.
- T-5: Add the source check and the test for candidate order. Covers R-3, R-4; depends on T-4.
- T-6: Run the load tests on this build as the "before" figures. Covers CR-43 in part; depends on T-5. **It must finish before T-7 is merged.**

### Enhancement

- T-7: Add V5, with tests for the lock timeout and for 1.0's migrations on the new schema. Covers CR-36 to CR-39, R-9, R-10; depends on T-4.
- T-8: Accept, validate, fingerprint and store `idleExpiryDays`. Covers CR-11 to CR-15, R-11, R-15; depends on T-7.
- T-9: Add `VisitLog`, and the step that decides and records together. Covers CR-16 to CR-20, CR-27, CR-29, R-8, R-13; depends on T-8.
- T-10: Add `VisitWriter` and `VisitRepository` with registration, `stored_through`, provisional visits, removal of silent instances, shutdown, settings and metrics. Covers CR-26, CR-28, CR-30 to CR-33, R-5 to R-7, R-14; depends on T-9.
- T-11: Extend details, the duplicate check and the tests for expired idle links. Covers CR-21 to CR-25, R-16; depends on T-10.

### Verification

- T-12: Add tests that upgrade a populated 1.0 database: links in every state, clicks and idempotency records. Check the upgrade with one million links and clicks. Covers CR-5, CR-7, CR-15, CR-36, CR-37, CR-39, CR-41; depends on T-11.
- T-13: Run a 1.0 image next to 1.1 during and after the upgrade, then roll back and return. Record the result. Covers CR-6, CR-38, R-9, R-17; depends on T-12.
- T-14: Run the load tests with idle links and report the figures next to T-6. Covers CR-35, CR-43, R-12; depends on T-6, T-11.
- T-15: Make `TraceabilityTest` require the CR ids and the risks above, with a list of those covered by a recorded check. Covers CR-42; depends on T-12 to T-14.

### Docs

- T-16: Update both contract copies, the annotations, `OpenApiExportTest` and the version number, including the encoded-slash correction. Covers CR-44, CR-46, CR-47; depends on T-11.
- T-17: Update both README files and the operations guide: new behaviour, upgrade, rollback, restore, new settings and metrics, crash loss, and the limits above. Covers CR-34, CR-45, CR-46; depends on T-13, T-16.
- T-18: Bring `architecture.md` and `requirements.md` in line with the code, including FR-16 and the differences listed above. Covers CR-34; depends on T-16.
- T-19: Run the documented examples against `docker compose up` on a clean checkout and record the result. Covers CR-48; depends on T-17.