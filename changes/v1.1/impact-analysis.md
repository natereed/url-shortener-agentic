# Impact analysis: URL shortener 1.1

This analysis is based on reading the baseline code; nothing was run. Citations are relative to the baseline folder. Statements about Flyway, PostgreSQL, Spring and Tomcat behaviour that the baseline does not show are marked *(framework)*. The task breakdown has a test for each one the design depends on.

**Summary**

- **Bug:** the duplicate check compares a hash of the URL without its fragment. Stored links are correct, and each row's `url` still has its fragment. The fix therefore compares fragments at lookup time and needs no migration or data repair.
- **Refactor:** the active/expired rule does exist twice, as the change request suspected. It moves into one component.
- **Enhancement:** two nullable columns on `links`, one on `idempotency_keys`, and a background visit writer that is separate from the click writer.
- **Points for the change-request owner:**
  - CR-17, CR-21 and CR-30 cannot all hold for a visit made at the very end of the grace period (R-3).
  - CR-42 is probably wider than what the service does today (R-10).

## Root cause

### How it happens

Example: one API key submits `https://example.com/guide#install`, then `https://example.com/guide#troubleshooting`.

1. The controller passes the submitted text on unchanged (`service/src/main/java/com/example/shortener/api/LinkController.java:108`), and `LinkService` validates it (`service/src/main/java/com/example/shortener/links/LinkService.java:219`).
2. `UrlPolicy.check` finds the first `#` (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:86`) and cuts the URL there (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:87`). The normalized value, `https://example.com/guide`, is the same for both requests (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:88`).
3. `LinkService` hashes that value (`service/src/main/java/com/example/shortener/links/LinkService.java:136`), so both requests have the same hash and take the same lock (`service/src/main/java/com/example/shortener/links/LinkService.java:143`).
4. The first request finds no duplicate and inserts a link. The row holds the full URL, fragment included, and the hash without it (`service/src/main/java/com/example/shortener/links/LinkService.java:168`).
5. The second request looks for an active link by owner and hash only (`service/src/main/java/com/example/shortener/links/LinkRepository.java:42`). It finds the first link, and nothing compares the two URLs.
6. The service answers 200 with the first link (`service/src/main/java/com/example/shortener/links/LinkService.java:152`). Its `url` and its redirect (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:104`) lead to `#install`.

This is the behaviour that the baseline specified (`requirements.md:38`, `requirements.md:194`), not a coding slip. Tests and the contract assert it too (`service/src/test/java/com/example/shortener/links/CreateLinkTest.java:125`, `openapi.yaml:59`).

Requests with an alias skip the check (`service/src/main/java/com/example/shortener/links/LinkService.java:139`) and are not affected.

### What is already wrong in stored data

| Data | State |
|---|---|
| `links.url` | Correct. It is stored exactly as submitted (`service/src/main/resources/db/migration/V2__create_links.sql:9`) |
| `links.normalized_url_hash` | Correct for its definition, but it cannot tell fragments apart (`service/src/main/resources/db/migration/V2__create_links.sql:10`) |
| Links that should exist | Missing. The second request created no row, so nothing records which URL was wanted |
| `idempotency_keys` | Some 200 records hold a response for the wrong fragment. They replay until they expire, 24 hours by default (`service/src/main/resources/application.yaml:11`). The record has only a hash of the request, so these cannot be identified |
| `click_events` | Visitors meant for the second URL were sent to the first, and count as clicks on that link. They cannot be separated |

Nothing here can be repaired reliably, which matches the change request's assumption that past mix-ups are not repaired. Because `url` is intact, CR-4 needs no data change.

## Impacted components

### Modules

| Module | Impact | Requirements |
|---|---|---|
| `UrlPolicy` | `ValidUrl` also returns the fragment (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:38`). `normalized` stays as it is | CR-1 to CR-4 |
| `LinkRepository` | Duplicate query (`service/src/main/java/com/example/shortener/links/LinkRepository.java:39`), column list (`service/src/main/java/com/example/shortener/links/LinkRepository.java:16`), insert (`service/src/main/java/com/example/shortener/links/LinkRepository.java:55`), and a new visit update | CR-1 to CR-6, CR-8, CR-13, CR-15, CR-16, CR-21 |
| `LinkService` | Duplicate check (`service/src/main/java/com/example/shortener/links/LinkService.java:144`), validation (`service/src/main/java/com/example/shortener/links/LinkService.java:213`), idempotency comparison (`service/src/main/java/com/example/shortener/links/LinkService.java:125`) | CR-1, CR-2, CR-6, CR-8 to CR-13 |
| `Link` | Loses `status` (`service/src/main/java/com/example/shortener/links/Link.java:11`) and gains the idle setting and latest visit | CR-6, CR-14, CR-15 |
| `CreateLinkCommand`, `CreateLinkRequest` | New field. Today every non-string value is marked as the wrong type (`service/src/main/java/com/example/shortener/api/CreateLinkRequest.java:56`), so numbers need their own handling | CR-8, CR-9, CR-10 |
| `IdempotencyRepository` | Reads and writes the idle setting that the request had (`service/src/main/java/com/example/shortener/links/IdempotencyRepository.java:28`, `service/src/main/java/com/example/shortener/links/IdempotencyRepository.java:41`) | CR-11, CR-12 |
| `RedirectController` | Uses the shared state decision (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:95`) and records a visit separately from the click (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:101`) | CR-6, CR-15, CR-17, CR-20, CR-28, CR-29 |
| `LinkResponse`, `LinkDetailsResponse` | Two optional fields. Status comes from the shared decision (`service/src/main/java/com/example/shortener/api/LinkDetailsResponse.java:25`) | CR-6, CR-23 to CR-27 |
| `LinkController` | Rendering of create and details (`service/src/main/java/com/example/shortener/api/LinkController.java:112`, `service/src/main/java/com/example/shortener/api/LinkController.java:130`) and its API descriptions (`service/src/main/java/com/example/shortener/api/LinkController.java:66`) | CR-6, CR-23, CR-26, CR-48 |
| `ClickWriter` | Shutdown only: it must drain at the same time as the visit writer (`service/src/main/java/com/example/shortener/analytics/ClickWriter.java:57`) | CR-31 |
| `OpenApiConfig`, `CodeParameter`, `StatsController` | Documentation of 400 (`service/src/main/java/com/example/shortener/api/CodeParameter.java:15`, `service/src/main/java/com/example/shortener/api/StatsController.java:51`) and the version (`service/src/main/java/com/example/shortener/api/OpenApiConfig.java:46`) | CR-43, CR-48 |
| New: `LinkLifecycle`, `PendingVisits`, `VisitWriter`, visit metrics | See Design | CR-6, CR-14 to CR-22, CR-28 to CR-34 |

### API operations

| Operation | Impact | Requirements |
|---|---|---|
| `POST /api/v1/links` | Fragment rule, new optional input, two optional output fields | CR-1 to CR-4, CR-8 to CR-13, CR-26, CR-27 |
| `GET /{code}` | Idle expiry gives 410, and a 302 restarts the period. 400 is documented | CR-15, CR-17, CR-20, CR-22, CR-28, CR-35, CR-43 |
| `GET /api/v1/links/{code}` | Two optional fields, wider meaning of `expired`. 400 is documented | CR-23 to CR-25, CR-27, CR-43 |
| `DELETE /api/v1/links/{code}` | Behaviour unchanged. 400 is documented | CR-22, CR-43 |
| `GET /api/v1/links/{code}/stats` | Behaviour unchanged. Its existing 400 covers only validation errors (`service/src/main/java/com/example/shortener/api/OpenApiConfig.java:113`) and must also allow `malformed-request` | CR-22, CR-43 |

### Tables, indexes and settings

| Item | Impact | Requirements |
|---|---|---|
| `links` | Two nullable columns, `idle_expiry_days` and `last_visited_at` (`service/src/main/resources/db/migration/V2__create_links.sql:5`). Until now the only update to a link was its deletion (`service/src/main/java/com/example/shortener/links/LinkRepository.java:77`); idle links will be updated regularly | CR-8, CR-10, CR-15, CR-37 to CR-39 |
| `idempotency_keys` | One nullable column, `idle_expiry_days` (`service/src/main/resources/db/migration/V3__create_idempotency_keys.sql:1`) | CR-11, CR-12, CR-39 |
| `links_dedupe_idx` | Unchanged and still used. The fragment is checked on the rows it finds (`service/src/main/resources/db/migration/V2__create_links.sql:21`) | CR-1 to CR-4 |
| New setting `shortener.idle-grace-period` (`SHORTENER_IDLE_GRACE_PERIOD`), default `10m` | Added to `application.yaml` and checked in `ShortenerProperties` (`service/src/main/java/com/example/shortener/config/ShortenerProperties.java:30`) | CR-18 |
| `clicks.drain-limit` | Also limits the visit drain (`service/src/main/resources/application.yaml:29`) | CR-31 |

### Tests, build and documents

- `CreateLinkTest.returnsDuplicate` must change, because it expects `#a` and `#b` to match (`service/src/test/java/com/example/shortener/links/CreateLinkTest.java:123`).
- The change request also expects the fragment cases of `UrlPolicyTest.normalizes` to change (`service/src/test/java/com/example/shortener/links/UrlPolicyTest.java:26`). With this design their expected values stay true, because `normalized` is still the comparison key without the fragment. The test should gain the expected fragment and a new display name.
- `TestProperties` calls the `ShortenerProperties` constructor by position (`service/src/test/java/com/example/shortener/TestProperties.java:34`), so the new setting requires an edit there. This belongs to the enhancement, not the refactor.
- `TraceabilityTest` fixes the number of ids and does not recognise `CR-n` (`service/src/test/java/com/example/shortener/TraceabilityTest.java:24`, `service/src/test/java/com/example/shortener/TraceabilityTest.java:25`). It must be extended for CR-46.
- The contract exists twice: `openapi.yaml` and the copy that the test reads (`service/src/test/java/com/example/shortener/OpenApiExportTest.java:33`). Both must change for CR-43 and CR-48.
- If the version becomes 1.1.0, the jar name changes in `service/pom.xml:15`, `service/Dockerfile:7`, `service/Dockerfile:18` and `docs/README.md:58`.
- There are two READMEs, `docs/README.md` and `service/README.md`. CR-49 affects both.

### Looks related, but is not affected

- **Statistics.** They find the link in any state (`service/src/main/java/com/example/shortener/analytics/StatsService.java:55`) and read only `click_events`, so CR-22 holds without a change.
- **Click queue, click storage and visitor hash.** Visits do not pass through them (`service/src/main/java/com/example/shortener/analytics/QueueingClickRecorder.java:24`, `service/src/main/java/com/example/shortener/analytics/JdbcClickStore.java:24`).
- **Codes and aliases.** Codes stay reserved through the unique constraint (`service/src/main/resources/db/migration/V2__create_links.sql:15`), whatever the link's state.
- **Default expiry.** It is applied before the insert (`service/src/main/java/com/example/shortener/links/LinkService.java:230`) and simply becomes `expiresAt` of an idle link.
- **Idempotency cleanup.** Its `expires_at` is the record's own expiry, not a link's (`service/src/main/java/com/example/shortener/links/IdempotencyRepository.java:69`).
- **The request firewall.** CR-41 keeps it as it is (`service/src/main/java/com/example/shortener/security/SecurityConfig.java:74`).

### Where the documents differ from the code

| Document says | Code does |
|---|---|
| A value that cannot be a code gives 404 (`architecture.md:218`), "not 400" (`openapi.yaml:546`) | An encoded slash gives 400 before any controller runs (`service/src/main/java/com/example/shortener/security/SecurityConfig.java:87`), as tested in `service/src/test/java/com/example/shortener/ErrorsAndOperationsTest.java:70`. This is the contradiction in CR-43 |
| The create flow has no limit on concurrent creates (`architecture.md:188`) | A create may first wait for one of 10 permits (`service/src/main/java/com/example/shortener/links/LinkService.java:95`). Its time is read before that wait (`service/src/main/java/com/example/shortener/links/LinkService.java:91`), so the duplicate check may use a time that is several seconds old |
| Details derive the status (`architecture.md:244`); a second copy of the rule is not mentioned | The rule exists in Java (`service/src/main/java/com/example/shortener/links/Link.java:15`) and in SQL (`service/src/main/java/com/example/shortener/links/LinkRepository.java:44`) |
| `api` calls `links` (`architecture.md:34`) | `api` also calls `analytics` (`service/src/main/java/com/example/shortener/api/StatsController.java:5`), and `redirects` uses `api` and `security` (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:3`, `service/src/main/java/com/example/shortener/redirects/RedirectController.java:8`) |

The two copies of the rule agree today: both treat a link as expired from exactly `expiresAt`. The refactor therefore does not have to choose between them.

## Data flows

### Create

| Step | Before | After |
|---|---|---|
| Validate | `url`, `alias`, `expiresAt` | Also `idleExpiryDays`, reported together with the others (CR-9) |
| Idempotency lookup | Compares a hash of the three fields | Also compares `idleExpiryDays`, unless 1.0 wrote the record (CR-11, CR-12) |
| Lock | Owner and hash without the fragment | The same lock, so 1.0 and 1.1 instances exclude each other |
| Find a duplicate | Owner and hash; expiry is decided in SQL | Owner, hash **and fragment**. The rows are locked, and `LinkLifecycle` picks the first active one |
| Insert | 7 values | Also `idle_expiry_days`. `last_visited_at` stays null |
| Respond | 5 fields | Two more for an idle link only (CR-26, CR-27) |

### Redirect

| Step | Before | After |
|---|---|---|
| Read the link | One query by code (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:89`) | The same query with two more columns |
| Decide | `link.status(now)` | `LinkLifecycle`, using the stop time |
| Record, for `GET` only | Click to the queue | First the visit, if the link is idle, into `PendingVisits`. Then the click, as before. Each has its own error handling |
| Respond | 302 | 302, without waiting for either |

### Click and visit writing

- **Clicks, before and after:** unchanged. The queue is bounded, batches are inserted, and a batch is dropped after three failures (`service/src/main/java/com/example/shortener/analytics/ClickWriter.java:111`).
- **Visits, new:** `PendingVisits` keeps the latest time per link. Every second, `VisitWriter` does the following in one transaction for each group of up to 500 links:
  1. Lock the rows, skipping those that another transaction holds.
  2. Read the clock, then let `LinkLifecycle` decide whether each link is still active.
  3. Set `last_visited_at` to the later of the stored and the new time, for active links only.

  An entry is removed from memory only after the commit, and only if no newer visit has replaced it. After a failure or a skipped row, it stays for the next round.

### Details

Before, the status came from `expiresAt` and `deletedAt`. After, it comes from `LinkLifecycle`, and idle links also show `idleExpiryDays` and `idleExpiresAt`. The state comes only from the database, never from an instance's pending visits, so all instances agree (CR-34).

## Compatibility

### Existing clients

- They need to send nothing new, and links without idle expiry give exactly the same fields as before (CR-27). Existing tests check the field list (`service/src/test/java/com/example/shortener/links/CreateLinkTest.java:38`).
- **Visible change:** a request for the same page with a different fragment now gives 201 and a new code instead of 200 (CR-1).
- **Visible change:** a client that already sends `idleExpiryDays`, which 1.0 ignores, will see it validated and applied.

### Existing rows

- Links have null in both new columns, which means no idle expiry (CR-10). No existing row is rewritten (CR-5).
- The hash of existing links stays valid, because its definition does not change (CR-4).
- Existing idempotency records have null in the new column. Null means "written by 1.0, which did not look at `idleExpiryDays`", so that field is not compared. This matters for a client that already sent the field: its unchanged retry must be replayed, not answered with 422 (CR-12).

### Old and new instances side by side

| Situation | Result |
|---|---|
| 1.0 runs against the new schema | Works. Its statements name their columns (`service/src/main/java/com/example/shortener/links/LinkRepository.java:59`, `service/src/main/java/com/example/shortener/links/IdempotencyRepository.java:44`), and the new ones are nullable (CR-39) |
| A 1.0 instance restarts after the migration | Expected to start: Flyway by default ignores applied migrations that are newer than those it knows *(framework)*. T-20 checks this |
| 1.0 creates a link | Its hash and URL have the form that 1.1 expects, so CR-1 to CR-3 apply to it (CR-40) |
| 1.0 gets a request for another fragment of a link made by 1.1 | It returns the existing link, by 1.0's rules. The bug is only gone once all instances run 1.1 |
| Both get the same create at once | They take the same lock, so one link results (CR-2) |
| An idempotent create moves between versions | It is replayed in both directions, because the existing hash is unchanged. 1.0 ignores `idleExpiryDays`, as it always did |
| 1.0 serves an idle link | It redirects without restarting the period, and also after the stop time. Clients should use idle expiry only after the deployment |

**One accepted gap:** when 1.0 replaces an expired idempotency record that 1.1 wrote, it leaves the old value in the new column. A later retry on 1.1 could then get 422. This needs a key that is reused after the retention period while both versions run.

### The migration itself

- Adding nullable columns does not rewrite the table *(framework)*, so the time does not depend on the number of links (CR-38). This matters because a statement fails after 10 seconds without a reply (`docs/operations.md:183`).
- It needs a short exclusive lock on `links`. If it had to wait behind a statistics transaction, which may run for 5 seconds (`service/src/main/resources/application.yaml:35`), all redirects would queue behind it. The migration must therefore use a short lock timeout and retry (R-6).

## Design

### Bug fix: compare the fragment when looking for a duplicate

`UrlPolicy.check` returns the fragment as submitted: empty if there is no `#`, otherwise from the first `#` onwards. A bare `#` therefore differs from no fragment. The duplicate query gets one more condition:

```sql
AND coalesce(substring(url from '#.*$'), '') = :fragment
```

The hash, the lock and the schema do not change. This covers links from 1.0 before the upgrade (CR-4) and during it (CR-40) without any special case.

| Alternative | Why not |
|---|---|
| Include the fragment in the hash | Existing rows would need new hashes. 1.0 instances would no longer find 1.1's links and would keep writing old hashes, which breaks CR-39 and CR-40 |
| Rehash existing rows in a migration | Has the same problems, and would repeat Java's URL normalization in SQL |
| Add a fragment column | 1.0 would not fill it, so the URL would have to be compared anyway |
| Add an index that includes the fragment | Faster only when one key has very many fragments of one page. Building it would block 1.0's creates. It can be added later if needed (R-1) |

### Refactor: one component for a link's state

A new class `LinkLifecycle` in `links` has the only implementation of the rule. `Link.status` is removed.

- The redirect, the details and the duplicate check all call it (CR-6).
- The duplicate query loses its expiry condition and returns candidates in the same order as today, by id. `LinkService` takes the first active one. The rows are read in small portions and reading stops at the first match, so memory use stays bounded.
- `deleted_at IS NULL` stays in the query, because the partial index needs it. It only leaves out rows that the component would also reject.

No existing test uses `Link.status` or `LinkRepository` directly, so all tests can pass unedited (CR-7).

| Alternative | Why not |
|---|---|
| Keep an SQL copy next to the Java rule and test that they agree | Idle expiry makes the rule longer, and two copies would remain |
| Compute the state in SQL for every caller | The redirect would depend on the database's clock, and the rule would be hard to unit-test |
| Read only the newest candidate | Wrong if an operator restored an older deleted link, which the operations guide describes (`docs/operations.md:377`) |

### Enhancement: idle expiry

**The rule, in `LinkLifecycle`:**

- Idle deadline = later of `created_at` and `last_visited_at`, plus `idle_expiry_days` × 24 hours.
- Stop time = idle deadline plus grace period, or `expires_at` if that is earlier (CR-17, CR-19).
- Order: deleted, then expired from the stop time on, then active (CR-22).

**Schema.** V5 adds the two columns to `links`, with a check that the days are 1 to 365. The check is added as `NOT VALID`, which avoids scanning the table and still applies to every new or changed row *(framework)*. V6 adds the column to `idempotency_keys`. They are separate so that neither lock is held while waiting for the other.

**Request.** `idleExpiryDays` keeps its JSON type. A number is judged by value, so `30.0` is 30, and the range is checked before any conversion to an integer. A string, boolean, fraction or out-of-range number is a field error.

**Idempotency.** The existing hash still covers only the three old fields. The new column holds the request's `idleExpiryDays`, 0 if it had none, or null if 1.0 wrote the record.

| Alternative | Why not |
|---|---|
| Add the field to the hash | A create that sent the field to 1.0 would get 422 when retried on 1.1, which breaks CR-12 |
| Accept either the old or the new hash | Would miss a real difference when the first request to 1.1 had no `idleExpiryDays`, which breaks CR-11 |

**Storing visits.** `PendingVisits` and `VisitWriter` are in `links`, which owns the table.

- They are independent of the click pipeline, so a full queue, a failed batch or a failing recorder does not matter (CR-29).
- Memory grows with the number of different idle links visited, not with visits. There is no fixed limit, because dropping a visit could expire a link early.
- Failed writes are retried until they succeed (CR-30). Nothing is dropped except when a link is no longer active (CR-21) or the shutdown limit is reached.
- A visit to a link that is already past its idle deadline wakes the writer at once, because little time is left.

| Alternative | Why not |
|---|---|
| Update the link during the redirect | The redirect would wait for a write (CR-28) |
| Update links from the click batches | Dropped clicks would lose visits (CR-29) |
| Calculate the latest visit from `click_events` | Has the same loss, and adds a second query to every redirect |
| Keep visits in a separate table | Every redirect would need a join, also for links without idle expiry |
| Mark links as expired with a scheduled job | The state would be late by up to one run, and the job would be another place that decides |

**Late visits and new duplicates.** The duplicate check locks the rows it reads (`FOR NO KEY UPDATE`), and so does the visit writer. Either the create sees the stored visit, or the writer decides after the create has committed, with a later time, and rejects the visit. The two cannot both succeed, provided the clocks agree (R-4). This lock mode does not conflict with the foreign-key check of click inserts *(framework)*.

**Response.** Both fields are left out, not null, for other links. `expiresAt` is still shown as null.

- `idleExpiryDays`
- `idleExpiresAt`: the idle deadline, or `expiresAt` if earlier, without the grace period (CR-23)

**Grace period.** One setting, read at startup. It must be positive and at most 365 days. The upper limit prevents date overflow.

**Shutdown.** The visit writer stops after the web server, in the same phase as the click writer (`service/src/main/java/com/example/shortener/analytics/ClickWriter.java:23`). Both must drain in parallel. One after the other could take 60 seconds, which exceeds the 35-second phase limit (`service/src/main/resources/application.yaml:71`) and, together with the web server, the container's 75 seconds (`service/compose.yaml:34`).

**Metrics, without labels:** links with pending visits, visits stored, visits that came too late, and the age of the oldest visit that is not stored. An alert compares the last one with the grace period.

### Encoded slashes

Only documentation changes (CR-41 to CR-43). The 400 is added to the get, delete and redirect operations, and the statistics 400 also allows `malformed-request`.

## Risks

- R-1: **Many fragments of one page slow down creates.** All of them share one index entry, so the check reads each row. This mainly affects single-page applications. Mitigation: a test creates a link when the same key already has 10,000 links to other fragments of that URL, and 10,000 expired ones to the same fragment, and checks that it takes at most 200 ms.
- R-2: **1.0 and 1.1 calculate different hashes or locks**, so duplicates appear during deployment. Mitigation: a test compares the hash and the lock id with values recorded from 1.0.
- R-3: **A visit at the very end of the grace period is not stored in time.** CR-17 says it restarts the period, but CR-21 forbids reviving the link once the stop time has passed. An outage in those last moments has the same effect, so CR-30 fully holds only for visits made before the idle deadline. Mitigation: waking the writer at once. One test checks that a visit during the grace period is stored well within the normal one-second interval. Another checks that a visit before the deadline survives an outage shorter than the grace period. The operations guide describes the rest.
- R-4: **An expired link becomes active again**, next to a newer link for the same URL. Mitigation: a test on two instances runs creates and visit writes at the same time around the stop time, and checks that at most one link is active. Clocks that differ can still cause this, which the change request accepts. A redirect that arrives while a visit is being committed at the stop time can also get one 410 before the link works again.
- R-5: **Frequent updates to `links` slow down redirects.** Until now links were almost never updated. Mitigation: at most one update per link, instance and second, normally. The load test includes idle links and checks the CR-35 limits.
- R-6: **The migration blocks redirects on 1.0 instances.** Mitigation: a lock timeout of 500 ms with up to 8 attempts, less than the 10-second socket timeout in total. A test holds a lock on `links`, migrates, and checks that reads continue and the migration then succeeds.
- R-7: **The visit writer stops unnoticed**, and links in use expire. Mitigation: a test makes the store fail with several kinds of error and checks that the writer continues, visits are kept, and the age metric rises and falls.
- R-8: **One locked or problematic link blocks the others.** Mitigation: locked rows are skipped. A test locks one link and checks that visits to others are stored.
- R-9: **Visits use too much memory** during a long failure. Mitigation: one entry per link. A test makes 100,000 visits to 10 links while writing fails, and checks that 10 entries exist. The metric shows the number.
- R-10: **CR-42 may not describe current behaviour.** The firewall settings do not allow encoded backslashes, full stops or null characters (`service/src/main/java/com/example/shortener/security/SecurityConfig.java:76`), so `/a%5Cb` and `/a%2Eb` probably give 400 today, not 404 *(framework)*. Mitigation: a test records the actual result first. The recommendation is to keep that behaviour and document it, because allowing these characters would weaken the protection against path tricks. The change-request owner should confirm.
- R-11: **Existing responses change by accident.** Mitigation: tests compare the exact field names of create and details for a link without idle expiry, and check that `expiresAt` is still present as null.
- R-12: **Shutdown takes too long or loses visits.** Mitigation: a test stops the service while both writers have work and one is slow, and checks the total time and the stored visits.
- R-13: **An unusual number in `idleExpiryDays`**, such as `1e999999999`, uses much processing time or causes a 500. Mitigation: tests with very large, very small, negative and fractional numbers expect a quick 400.
- R-14: **The two copies of the contract differ.** The automated check reads only the copy. Mitigation: a check in the build or review compares the two files.

## Rollback

There are no down migrations (`docs/operations.md:181`), so each step must be safe to undo by deploying the old version.

| Step | How to go back | What remains |
|---|---|---|
| Bug fix | Deploy 1.0. No migration | Links with different fragments keep working. The bug returns for new requests |
| Refactor | Deploy the previous build. No migration | Nothing |
| Migrations V5 and V6 | Leave them in place. 1.0 ignores the new columns | Three unused columns |
| Migration fails | Each one is a single transaction, so nothing is half applied *(framework)*. 1.0 instances keep running. Fix the cause and start 1.1 again | Nothing |
| Enhancement | Deploy 1.0, or a 1.1 build without the enhancement | See below |

**Effects of going back after idle links exist:**

- Idle links never expire through lack of use. Those that had expired redirect again, possibly next to a newer link for the same URL.
- Visits are not recorded, although clicks still are.
- Fixed expiry and deletion work as before.

**Before deploying 1.1 again,** bring the visits up to date. Otherwise, links that were used in the meantime can expire at once. Stop idle links from being judged on old data by running this before the first 1.1 instance starts, and again when the last 1.0 instance has stopped:

```sql
UPDATE links l SET last_visited_at = GREATEST(l.last_visited_at, c.latest)
FROM (SELECT link_id, max(clicked_at) AS latest FROM click_events GROUP BY link_id) c
WHERE c.link_id = l.id AND l.idle_expiry_days IS NOT NULL;
```

It uses stored clicks, so dropped ones are missing. It can also make expired links active again.

**Do not drop the columns** to go back. That would lose the idle settings, and it needs a new migration. Do not edit Flyway's history. Restoring a backup is the last resort, because it loses newer links.

## Task breakdown

### Bugfix

- T-1: Record 1.0's behaviour as fixed test data: URL hashes, lock ids, idempotency hashes, and a populated V4 database with links, clicks and idempotency records. Include a create that sent `idleExpiryDays` to 1.0. Covers the basis for CR-4, CR-5, CR-12 and CR-45. No dependencies.
- T-2: Run the redirect load test on the released version and record p95 and p99. Covers the "before" part of CR-47. No dependencies.
- T-3: Add the regression test for the reported bug and show that it fails on the released code. Covers CR-44. No dependencies.
- T-4: Return the fragment from `UrlPolicy` and compare it in the duplicate query. Update `CreateLinkTest.returnsDuplicate` and `UrlPolicyTest.normalizes`. Test case, percent-encoding, an empty fragment and concurrent creates. Covers CR-1 to CR-4 and R-2; depends on T-1, T-3.
- T-5: Test the duplicate check with 10,000 fragments of one page. Covers R-1; depends on T-4.

### Refactor

- T-6: Add `LinkLifecycle`, use it in the redirect, the details and the duplicate check, and remove `Link.status` and the expiry condition in SQL. Edit no existing test. Repeat T-5 with 10,000 expired links. Covers CR-6, CR-7 and R-1; depends on T-4, T-5.

### Enhancement

- T-7: Add migrations V5 and V6 with a short lock timeout and retries. Test them against a held lock. Covers CR-37 to CR-39 and R-6; depends on T-6.
- T-8: Add and validate the grace-period setting, and update `TestProperties`. Covers CR-18; depends on T-6.
- T-9: Add the idle rule to `LinkLifecycle`, with unit tests at each boundary. Covers CR-14, CR-17, CR-19, CR-20, CR-22; depends on T-7, T-8.
- T-10: Accept, validate and store `idleExpiryDays`, with and without an alias and for duplicates. Covers CR-8 to CR-10, CR-13 and R-13; depends on T-7, T-9.
- T-11: Compare `idleExpiryDays` for idempotent retries, including records from 1.0. Covers CR-11, CR-12; depends on T-1, T-10.
- T-12: Add the two response fields and use the shared state in the details. Covers CR-23 to CR-27 and R-11; depends on T-10.
- T-13: Add `PendingVisits` and record visits in the redirect, separately from clicks. Covers CR-15, CR-28, CR-29, CR-36 and R-9; depends on T-9.
- T-14: Add `VisitWriter`, row locking in the duplicate check, retries and metrics. Covers CR-16, CR-21, CR-30, CR-32 to CR-34, R-3, R-4, R-7, R-8; depends on T-13.
- T-15: Drain visits and clicks in parallel at shutdown. Covers CR-31 and R-12; depends on T-14.
- T-16: Update the generated API document and both copies of the contract: the fragment rule, idle expiry, 400 responses and version. Covers CR-43, CR-48 and R-14; depends on T-12, T-17.

### Verification

- T-17: Record the current responses for encoded slashes and other blocked characters on all operations with a code, and get a decision on R-10. Covers CR-41, CR-42 and R-10. No dependencies, and best done early.
- T-18: Upgrade the database from T-1 by starting 1.1, and check links, clicks, duplicates and retries. Covers CR-4, CR-5, CR-10, CR-12, CR-37, CR-45; depends on T-11, T-14.
- T-19: Upgrade a database with one million links and one million clicks at default settings. Covers CR-38; depends on T-7.
- T-20: Run the released 1.0 next to 1.1 on the upgraded database. Check creates, redirects, details, deletions, statistics, retries and a restart of 1.0. Then roll back to 1.0 and forward again. Covers CR-39, CR-40 and the rollback steps; depends on T-15.
- T-21: Run the load tests with idle links included, and report the figures next to those from T-2. Covers CR-35, CR-47 and R-5; depends on T-2, T-15.
- T-22: Add new threats and mitigations to the threat model, extend `TraceabilityTest` to CR and new M ids, and run `mvn verify`. Covers CR-46; depends on T-16, T-18.

### Docs

- T-23: Update both READMEs: the fragment rule, idle expiry, the setting, a deadline that can be in the past, and the 400 and 404 rules. Run the examples against `docker compose up`. Covers CR-43, CR-49; depends on T-16.
- T-24: Update the operations guide: early expiry and how to recognise it, crash losses, choosing and changing the grace period, new metrics, migrations, the order of a rolling upgrade, and the rollback steps with the visit update. Covers CR-50; depends on T-14, T-20.
- T-25: Update the architecture document, including the differences listed under Impacted components. Depends on T-15.