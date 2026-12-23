# Impact analysis: URL shortener 1.1

This analysis is based on reading the baseline code. Nothing was built, run or measured for it. Points that rest on expected PostgreSQL, Flyway or Spring behaviour are listed under Risks, each with a test that settles it.

**Main conclusions**

- **Fragment bug:** the fragment is cut off before the duplicate check. The fix compares fragments in the duplicate query and keeps the stored hash as it is. It then works for 1.0's rows, including those 1.0 writes during a deployment, without rewriting data.
- **Refactor:** the active/expired rule moves into one SQL expression that every read uses. The enhancement reuses it when storing visits.
- **Idle expiry:** two nullable columns on `links`, and a per-instance map of latest visits, written every second by its own thread.
- **Idempotency:** 1.0 ignored `idleExpiryDays`, so simply adding it to the request hash would break some retries. A separate marker column avoids this.

## Root cause

**How the bug happens.** A client creates `/guide#install`, then the same key submits `/guide#troubleshooting`.

1. `UrlPolicy.check` finds the `#` (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:86`) and keeps only the text before it (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:87`). Both URLs get the same `normalized` value (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:88`).
2. `LinkService` hashes that value (`service/src/main/java/com/example/shortener/links/LinkService.java:136`). The hash is the only form of the URL used from here on in the check.
3. Without an alias, it locks on the key and hash (`service/src/main/java/com/example/shortener/links/LinkService.java:143`) and looks for a duplicate (`service/src/main/java/com/example/shortener/links/LinkService.java:144`).
4. The query matches on owner and hash (`service/src/main/java/com/example/shortener/links/LinkRepository.java:42`) and never looks at the stored `url`. It returns the oldest match (`service/src/main/java/com/example/shortener/links/LinkRepository.java:45`), which is the `#install` link.
5. The service answers 200 with that link (`service/src/main/java/com/example/shortener/links/LinkService.java:152`). The body shows the first URL, so an attentive client could notice.
6. The redirect sends the stored URL (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:104`), so visitors land on the wrong section. The redirect itself is correct.

The code does what baseline FR-16 asks (`requirements.md:38`), and the baseline named this consequence as an open question (`requirements.md:194`). The requirement was wrong, not its implementation. A test asserts the behaviour (`service/src/test/java/com/example/shortener/links/CreateLinkTest.java:125`).

Requests with an alias skip the check (`service/src/main/java/com/example/shortener/links/LinkService.java:139`), so they are not affected.

**What is wrong in stored data**

| Data | State |
|---|---|
| `links.url` | Correct. It is the first requester's URL exactly as submitted |
| `links.normalized_url_hash` (`service/src/main/resources/db/migration/V2__create_links.sql:10`) | Omits the fragment on every row. Harmless once the query also compares the fragment |
| Missing links | The second requester's URL was never stored, so affected requests cannot be found or repaired |
| `idempotency_keys.response_body` (`service/src/main/resources/db/migration/V3__create_idempotency_keys.sql:6`) | May hold a 200 with the wrong link. It is replayed until the record expires, 24 hours by default. The change request accepts this |
| `click_events` | Clicks meant for several fragments are counted on one link. They cannot be separated |

Requesters who were given the same link also share its expiry and deletion.

## Impacted components

### Code

| Component | Change | Requirements |
|---|---|---|
| `UrlPolicy.ValidUrl` (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:38`) | Also returns the fragment: from `#` onwards, or an empty string. `normalized` stays without it | CR-1, CR-3 |
| `LinkRepository.findActiveDuplicate` (`service/src/main/java/com/example/shortener/links/LinkRepository.java:39`) | Compares the fragment, then uses the shared state rule | CR-1 to CR-4, CR-6, CR-22 |
| `LinkRepository` column list, insert and mapping (`service/src/main/java/com/example/shortener/links/LinkRepository.java:16`, `service/src/main/java/com/example/shortener/links/LinkRepository.java:55`, `service/src/main/java/com/example/shortener/links/LinkRepository.java:97`) | Return status, idle setting and idle deadline | CR-6, CR-8, CR-23 |
| `Link` (`service/src/main/java/com/example/shortener/links/Link.java:5`) | Carries the decided status and idle values. `status(now)` (`service/src/main/java/com/example/shortener/links/Link.java:11`) is removed | CR-6, CR-23 |
| `LinkService` | Passes the fragment and idle setting on, validates the new field after `expiresAt` (`service/src/main/java/com/example/shortener/links/LinkService.java:231`), and accepts visits | CR-1, CR-8 to CR-13, CR-15 |
| `CreateLinkCommand` (`service/src/main/java/com/example/shortener/links/CreateLinkCommand.java:7`) | New numeric value. `fingerprint()` (`service/src/main/java/com/example/shortener/links/CreateLinkCommand.java:18`) does **not** change | CR-8, CR-11, CR-12 |
| `IdempotencyRepository` find and save (`service/src/main/java/com/example/shortener/links/IdempotencyRepository.java:28`, `service/src/main/java/com/example/shortener/links/IdempotencyRepository.java:41`) | Read and write the idle marker | CR-11, CR-12 |
| `CreateLinkRequest` (`service/src/main/java/com/example/shortener/api/CreateLinkRequest.java:48`) | Reads the number. The existing `value` helper marks every non-string as a wrong type (`service/src/main/java/com/example/shortener/api/CreateLinkRequest.java:56`), so it cannot be reused | CR-8, CR-9 |
| `LinkResponse` (`service/src/main/java/com/example/shortener/api/LinkResponse.java:35`) | Two new fields, left out when null. The details response includes them because it unwraps this record (`service/src/main/java/com/example/shortener/api/LinkDetailsResponse.java:12`) | CR-23, CR-24, CR-26, CR-27 |
| `LinkDetailsResponse` (`service/src/main/java/com/example/shortener/api/LinkDetailsResponse.java:25`) | Uses the decided status. New description of `expired` | CR-6, CR-25, CR-48 |
| `RedirectController` (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:95`) | Uses the decided status, and records a visit separately from the click | CR-6, CR-15, CR-20, CR-28, CR-29 |
| `ClickWriter` (`service/src/main/java/com/example/shortener/analytics/ClickWriter.java:57`) | Shutdown only: must drain in parallel with the new visit writer | CR-31 |
| `ShortenerProperties` (`service/src/main/java/com/example/shortener/config/ShortenerProperties.java:14`) | New grace-period setting with validation | CR-18 |
| New, in `links` | `LinkState` (the rule), `VisitTracker` (the map), `VisitWriter` (the thread) and visit metrics | CR-6, CR-15 to CR-21, CR-28 to CR-34 |

### API operations

| Operation | Change | Requirements |
|---|---|---|
| `POST /api/v1/links` | New input and output fields, new duplicate rule. Its description says that the fragment is removed (`service/src/main/java/com/example/shortener/api/LinkController.java:66`) | CR-1 to CR-3, CR-8 to CR-13, CR-26, CR-48 |
| `GET /api/v1/links/{code}` | New fields and meaning of `expired`; 400 documented (`service/src/main/java/com/example/shortener/api/LinkController.java:120`) | CR-23 to CR-25, CR-43 |
| `DELETE /api/v1/links/{code}` | Only the 400 is documented (`service/src/main/java/com/example/shortener/api/LinkController.java:139`) | CR-43 |
| `GET /api/v1/links/{code}/stats` | The existing 400 covers only invalid periods (`service/src/main/java/com/example/shortener/api/StatsController.java:51`), so it must also allow `malformed-request` | CR-43 |
| `GET /{code}` | Idle links can expire; 400 documented (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:82`) | CR-17, CR-20, CR-43 |

**Encoded slashes.** The firewall rejects such paths deliberately (`service/src/main/java/com/example/shortener/security/SecurityConfig.java:71`), and its handler answers 400 `malformed-request` (`service/src/main/java/com/example/shortener/security/SecurityConfig.java:89`). The code parameter's description says "404, not 400" (`service/src/main/java/com/example/shortener/api/CodeParameter.java:15`), as does the contract (`openapi.yaml:546`). Only the text is wrong (CR-41 to CR-43). The rejection happens before authentication, so management paths also get 400 without a key.

### Tables and indexes

| Object | Change | Requirements |
|---|---|---|
| `links` (`service/src/main/resources/db/migration/V2__create_links.sql:5`) | `idle_expiry_days smallint` and `last_visited_at timestamptz`, both nullable | CR-8, CR-10, CR-15, CR-37 |
| `links_dedupe_idx` (`service/src/main/resources/db/migration/V2__create_links.sql:21`) | Unchanged | CR-39 |
| New `links_dedupe_fragment_idx` | Key, hash and fragment, with the same condition as `links_dedupe_idx` | CR-1, CR-2, CR-38 |
| `idempotency_keys` (`service/src/main/resources/db/migration/V3__create_idempotency_keys.sql:1`) | `idle_expiry_days smallint`, nullable | CR-11, CR-12 |

### Configuration, build and tests

- **New setting:** `shortener.idle-expiry.grace-period`, from `SHORTENER_IDLE_EXPIRY_GRACE_PERIOD`, default `10m` (CR-18).
- **Test helper:** `TestProperties` calls the configuration constructor directly (`service/src/test/java/com/example/shortener/TestProperties.java:34`), so the new setting requires an edit there. This falls in the enhancement, not the refactor.
- **Contract check:** it requires identical response statuses (`service/src/test/java/com/example/shortener/OpenApiExportTest.java:51`) and property names (`service/src/test/java/com/example/shortener/OpenApiExportTest.java:68`). Annotations, the contract and its copy in `service/src/test/resources/contract/openapi.yaml` must change together (CR-48).
- **Traceability check:** it expects exactly 66 mitigations (`service/src/test/java/com/example/shortener/TraceabilityTest.java:24`) and does not recognise CR ids (`service/src/test/java/com/example/shortener/TraceabilityTest.java:25`). It must be extended (CR-46).
- **Load test:** it asserts an exact total number of clicks (`service/src/test/java/com/example/shortener/LoadTest.java:73`), so a second redirect test must not disturb that count (CR-47).
- **Version 1.0.0** is written in `service/pom.xml:15`, `service/Dockerfile:7`, `service/Dockerfile:18`, `service/src/main/java/com/example/shortener/api/OpenApiConfig.java:46`, `openapi.yaml:4` and `docs/README.md:58`.

### Documentation

| Text to correct | Requirement |
|---|---|
| Fragment rule: `openapi.yaml:60`, `docs/README.md:229` | CR-48, CR-49 |
| Fields that an idempotent retry compares: `docs/README.md:236` | CR-49 |
| Meaning of `expired`: `openapi.yaml:743` | CR-48 |
| Migrations, and what waits in memory: `docs/operations.md:174`, `docs/operations.md:15` | CR-50 |

There are two READMEs. `docs/README.md` holds the full API and settings reference, and `service/README.md` is a short version. Both need idle expiry and the new setting.

### Related, but not affected

- **Statistics.** `StatsService` reads the link only for ownership and id (`service/src/main/java/com/example/shortener/analytics/StatsService.java:55`) and ignores its status.
- **Click pipeline.** `click_events`, `ClickQueue`, `JdbcClickStore`, `QueueingClickRecorder` and the `ClickRecorder` interface keep their behaviour. Idle expiry does not read clicks, because clicks may be dropped (CR-29).
- **Soft delete** (`service/src/main/java/com/example/shortener/links/LinkRepository.java:75`) works in any state.
- **Codes and aliases.** The unique code constraint already prevents reuse after any kind of expiry (CR-22).
- **Security, rate limits, health checks and `IdempotencyCleaner`.** The firewall settings do not change (CR-41).
- **`UrlPolicyTest.normalizes`.** The change request expects its fragment cases to change. In this design `normalized` still excludes the fragment, so they still pass. Only `CreateLinkTest.returnsDuplicate` must change its assertion. The other test needs a clearer name and new fragment cases.

### Where the architecture document and the code differ

- **State rule.** The document describes status only under details (`architecture.md:244`). The code has the rule twice, as the change request suspected: in `service/src/main/java/com/example/shortener/links/Link.java:15` and `service/src/main/java/com/example/shortener/links/LinkRepository.java:44`. **Confirmed.** The index also repeats the "not deleted" part (`service/src/main/resources/db/migration/V2__create_links.sql:22`).
- **Malformed codes.** The document says that they get 404 (`architecture.md:218`). The firewall answers some of them with 400 first.
- **Limit on creates.** The code allows 10 creates at a time (`service/src/main/java/com/example/shortener/links/LinkService.java:65`). The document does not mention this.
- **Package dependencies.** The document says that `redirects` calls `links` (`architecture.md:34`). It also uses `api` and `security` (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:3`, `service/src/main/java/com/example/shortener/redirects/RedirectController.java:8`).
- **No-op `ClickRecorder`.** The document mentions one (`architecture.md:38`). It no longer exists.

## Data flows

### Create

| Step | Before | After |
|---|---|---|
| Read the body | `url`, `alias`, `expiresAt`; other fields ignored | Also `idleExpiryDays`, as a number |
| Validate | Errors are collected and reported after the idempotency lookup (`service/src/main/java/com/example/shortener/links/LinkService.java:132`) | Same, with the new field last |
| Idempotency | Compare `request_hash` (`service/src/main/java/com/example/shortener/links/LinkService.java:125`) | Compare `request_hash`, then the idle marker if the record has one |
| Lock | Key and fragment-free hash | Unchanged, so 1.0 and 1.1 exclude each other |
| Find a duplicate | Same key and hash, active | Same key, hash **and fragment**, active by the shared rule |
| Insert | Seven columns (`service/src/main/java/com/example/shortener/links/LinkRepository.java:59`) | Also `idle_expiry_days` |
| Respond | Five fields | Same five, plus two for an idle link |

### Redirect

- **Before:** read the link, take the time (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:94`), decide the status in Java, record a click for `GET`, and answer 302.
- **After:** take the time, then read the link with its status already decided for that time. For a `GET` of an active idle link, put the visit in the in-memory map. Then record the click as before and answer 302.

The visit is recorded before the click and outside the click's `try` block (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:110`), so a failing click recorder cannot prevent it.

### Click writing and visit writing

- **Clicks, before and after:** a bounded queue, batches of up to 500 and three attempts, after which the batch is dropped (`service/src/main/java/com/example/shortener/analytics/ClickWriter.java:111`). Unchanged.
- **Visits, new:** the map holds the latest visit per idle link. Every second, a separate thread:
  1. takes a snapshot of the map, in groups of at most 500 links
  2. locks the rows that are free, skipping locked ones
  3. updates `last_visited_at` where the visit is newer and the link will still be active in 5 seconds
  4. removes the handled entries, unless a newer visit has arrived.

  Skipped or failed entries stay in the map and are tried again a second later, without a limit.

### Details

- **Before:** read by code and owner, then `Link.status(now)`.
- **After:** the same read returns the status and the idle deadline. For an idle link the response adds `idleExpiryDays` and the deadline. The deadline ignores the grace period, while the status includes it, so a link can be `active` with a deadline in the past (CR-23, CR-25).

## Compatibility

### Existing clients

- Requests without `idleExpiryDays` get responses with exactly the 1.0 fields (CR-27). `CreateLinkTest.createsLink` already checks this (`service/src/test/java/com/example/shortener/links/CreateLinkTest.java:38`).
- **Intended change:** URLs that differ in the fragment now give 201 with a new code, where 1.0 gave 200.
- A client that already sends `idleExpiryDays`, which 1.0 ignored, will see it validated and applied.

### Existing rows

- Migrations rewrite no rows. New columns are null, which means no idle expiry (CR-5, CR-10).
- The fragment is read from the stored `url`, so 1.0's links are compared correctly without a backfill (CR-4).
- `request_hash` is computed as in 1.0, so existing idempotency records still match (CR-12).

### Old and new instances together

| Situation | Result |
|---|---|
| 1.0 reads or writes the upgraded tables | Works. It names its columns in every query and insert, and the new ones are nullable |
| 1.0 and 1.1 create the same URL at once | One link. Both use the same lock and hash |
| 1.0 creates a link after the upgrade | It has a full `url` and a fragment-free hash, like every row, so 1.1 handles it (CR-40) |
| 1.0 looks for a duplicate among 1.1's links | It returns the oldest link with the same base URL, by 1.0's rules (CR-39) |
| A create with an `Idempotency-Key` moves between versions | It replays in both directions, because `request_hash` is the same |
| 1.0 serves an idle link | It redirects without storing a visit, even after the link has idled out |
| 1.0's duplicate check meets an idled-out link | It treats the link as active and returns it |

The last two rows are why clients should use `idleExpiryDays` only once all instances run 1.1. The shortest period is one day. A link created during a deployment therefore cannot idle out within its first 24 hours, whichever instance serves its visits.

**Locks while migrating.** 1.0 instances keep running at this time:

- **The new index** blocks creates and deletes until it is built, but not redirects. Creates or deletes that exceed their timeouts get 503.
- **The new columns** need a very short exclusive lock on `links`. A long statistics request can delay it, and redirects then queue behind it. The migration therefore gives up after 2 seconds (see R-4).

## Design

### Bug fix: compare the fragment in the query

Keep the hash, and add a condition to the duplicate query on this expression over `url`:

```sql
(CASE WHEN strpos(url, '#') > 0 THEN substr(url, strpos(url, '#')) ELSE '' END) COLLATE "C" = :fragment
```

The `#` is part of the value, so an empty fragment differs from none (CR-3).

**Migration V5** adds an index on key, hash and this expression. Correctness does not depend on it, but speed does. Apps that put their route in the fragment have one base URL for all pages, so thousands of links can share a hash. Without the index, each create would read all of them while holding the lock.

| Alternative | Why not |
|---|---|
| Include the fragment in the hash and recompute old rows | 1.0 keeps writing fragment-free hashes during a deployment, which breaks CR-40. The two versions would also use different locks and could create duplicates (CR-2). All rows with a fragment need rewriting |
| Add a second hash column | Rows from 1.0 would have none, so the `url` comparison is needed anyway |
| Compare candidates in Java | Transfers every link with the same base URL |
| `CREATE INDEX CONCURRENTLY` | Avoids blocking creates, but cannot run in a transaction, needs special Flyway settings and can leave an invalid index. Worth reconsidering for databases much larger than CR-38 assumes |

### Refactor: one rule, in SQL

`LinkState` holds one SQL expression that turns a row and a time into `ACTIVE`, `EXPIRED` or `DELETED`. Redirects, details and the duplicate check all select it. The duplicate query keeps `NOT custom_alias AND deleted_at IS NULL`, only so that PostgreSQL can use the index.

SQL is the better place because the duplicate check filters in the database, and storing a visit must check the state in the same transaction. A rule in Java would need an SQL copy for both.

| Alternative | Why not |
|---|---|
| Rule in Java, with the duplicate check filtering candidates | Transfers all expired links for the same URL, and still needs an SQL copy for storing visits |
| One class with a Java and an SQL version | Two versions can drift apart, which is the present problem |
| A database view or function | Changes the rule through migrations, separately from the code that is being deployed |

**One timing difference.** The redirect must take the time before its read instead of after it. If the database is slow, a link that expires during the read, a few seconds at most, may still redirect. The response is correct for the time the request was processed. No existing test calls `Link.status` or builds a `Link`, so CR-7 can hold.

### Enhancement: idle expiry

**State.** With `V` as the latest stored visit, or creation if there is none:

- idle deadline shown to clients: the earlier of `expires_at` and `V + days × 24 hours`
- stop time: the earlier of `expires_at` and `V + days × 24 hours + grace period`.

Both are part of `LinkState`. The calculation uses hours, not calendar days, so the session's time zone has no effect. The suggested field name for the deadline is `idleExpiresAt`; the contract stage decides.

**Migration V6** adds the two `links` columns, a check that the setting is 1 to 365, and the idempotency marker. The check is added as `NOT VALID`: it applies to new rows without scanning old ones, which are all null.

**Storing visits.** The design choices, with reasons:

- **A map, not a queue.** Only the latest visit matters, so many visits to a link need one entry and one update per second.
- **A separate thread.** The click writer can be busy with retries for many seconds.
- **Unlimited retries.** Entries are small, and dropping one could expire a link in use (CR-30).
- **Skipping locked rows.** Instances cannot deadlock, and one locked link does not delay the others. The lock is a "no key update" lock, which does not conflict with inserting clicks.
- **The 5-second margin.** A visit is stored only if the link would still be active 5 seconds later, and the transaction is limited to 2 seconds. Without the margin, a create could see the link as expired and make a new one just before the visit's commit revives the old one (CR-20, CR-21). CR-17 allows visits in the last moments not to count.
- **A fixed one-second interval,** separate from the click flush interval. An operator can set that one to an hour, which would exceed the grace period.

**Shutdown.** Spring's default stops components of the same phase one after another, and the visit writer would add a second 30-second drain. Both writers will therefore drain on their own threads, in the same phase and at the same time. The total stays within the 35-second phase limit (`service/src/main/resources/application.yaml:71`) and the 75 seconds given to the container.

**Grace period.** Accept 1 minute to 30 days. A shorter value would leave little room for write delays and clock differences. A bare number means milliseconds, so `600` is caught as an error. The upper limit keeps date calculations in range.

**Idempotency.** `request_hash` keeps its 1.0 inputs. The marker holds the submitted days, 0 for none, or null if 1.0 wrote the record. 1.1 compares the marker only if it is not null.

- If the setting were added to the hash instead, a 1.0 client that sent the then-ignored field and retried after the upgrade would get 422, against CR-12.
- **Limit of this approach:** for a record written by 1.0, a retry with a different `idleExpiryDays` gets the original response, not 422, because 1.0 did not record the field. This ends when 1.0's records expire. It is a small exception to CR-11.

**Validating the number.** Check that it is a JSON number, compare it with 1 and 365, and only then check that it is whole. In the other order, an input such as `1e999999999` could use a lot of memory. `30.0` is accepted.

**Metrics** (no labels): visits waiting, age of the oldest waiting visit, visits stored, and visits rejected because the link had stopped or was about to. The age can be compared directly with the grace period (CR-50).

| Alternative | Why not |
|---|---|
| Calculate the latest visit from `click_events` | Clicks may be dropped (CR-29), and each redirect would need another query |
| Update the link during the redirect | The visitor would wait for a write (CR-28) |
| Add visits to click batches | They would be lost with a full queue or a failed batch (CR-29) |
| Move `expires_at` with each visit | Changes the meaning of `expiresAt` (CR-24), and loses the fixed expiry (CR-19) |
| A separate table for idle state | Smaller updates, but every redirect needs a join and every create a second insert. Reconsider if updates to `links` prove costly in the load test |
| A scheduled job that marks links as expired | Expiry would depend on the job's timing, and the redirect would need the rule anyway |

## Risks

- R-1: Building the V5 index on one million links takes longer than the 10-second socket timeout (`service/src/main/resources/application.yaml:47`), so the upgrade fails. **Mitigation:** V5 contains only the index. A test upgrades a 1.0 database with one million links and one million clicks using default settings, and reports the time (CR-38).
- R-2: The index is not used because the query's expression differs from it, and creates slow down unnoticed. **Mitigation:** a test creates 10,000 links that differ only in the fragment and checks that the query plan uses `links_dedupe_fragment_idx`.
- R-3: The refactor changes a result at the exact moment of expiry. **Mitigation:** the existing tests pass unedited (CR-7). A new test checks one microsecond before, at and after the expiry, and that redirect, details and duplicate check agree (CR-6).
- R-4: Adding columns waits behind a long query and holds up redirects on 1.0. **Mitigation:** V6 sets a 2-second lock timeout, fails cleanly and succeeds at the next start. A test holds a lock, sees startup fail, releases it and starts again.
- R-5: A visit revives an expired link, so two links for one URL are active. **Mitigation:** the 5-second margin and the state check when storing. Tests store a visit just before the margin, inside it and after the stop time, and check that a link created since then stays the only active one (CR-20, CR-21).
- R-6: The margin and write interval slightly shorten the outage that CR-30 covers. A link visited just before its deadline survives an outage of the grace period less about 8 seconds. **Mitigation:** document it. A test blocks visit storage for part of the grace period and checks that the link stays active afterwards.
- R-7: The map of waiting visits grows during a long write failure. It has one entry per idle link visited, not per visit. **Mitigation:** a metric and an alert. A test sends 10,000 visits to one link and finds one entry.
- R-8: An older visit from another instance moves the deadline back. **Mitigation:** the update applies only to newer visits. A test runs two instances and stores visits in reverse order (CR-16, CR-34).
- R-9: The two writers drain one after the other and shutdown exceeds its limit. **Mitigation:** a test makes both stores hang and checks that shutdown ends within one drain limit plus a small allowance (CR-31).
- R-10: Idempotent retries break across versions. **Mitigation:** tests use records with hashes produced by 1.0, with and without the then-ignored field, and cover every marker value (CR-11, CR-12).
- R-11: Frequent updates to `links` slow redirects. Each instance updates a link at most once a second. **Mitigation:** the load test compares p95 and p99 before and after, with idle links (CR-35, CR-47).
- R-12: Unusual numbers in `idleExpiryDays` cause a 500, or are rounded and accepted. The JSON parser may turn decimals into floating-point values. **Mitigation:** tests for `0`, `366`, `1.5`, `30.0`, `1e999999999`, `365.00000000000000001`, `"30"`, `true`, `[]` and `null` (CR-9, CR-10).
- R-13: Version 1.0 does not start on the upgraded database because Flyway finds unknown migrations. By default it should ignore newer ones, and the baseline does not change that setting. **Mitigation:** start the released 1.0 build against an upgraded database and run its main journey (CR-39).
- R-14: The visit writer stops and links in use expire. **Mitigation:** the thread catches and logs failures, and the oldest-visit metric shows a stall. A test makes the store fail several times and then checks that visits are stored.

## Rollback

There are no down migrations (`docs/operations.md:181`). V5 and V6 only add objects that 1.0 does not use, so **going back means deploying 1.0 and leaving the schema as it is.** This depends on R-13, which must be tested before the release. Back up before upgrading.

| After | How to go back | Effect |
|---|---|---|
| **Bug fix** (V5) | Deploy 1.0 | The bug returns. Links created by 1.1 keep working. For a base URL with several links, 1.0 returns the oldest |
| **Refactor** (no migration) | Deploy the previous build | None |
| **Enhancement** (V6) | Deploy 1.0, or the refactor build | Idle links stop expiring, and idled-out links **work again**. `idleExpiryDays` is ignored. Visits are not recorded |
| **A failed migration** | Nothing to undo | Each runs in a transaction. The new instance exits, and 1.0 keeps running |

**Upgrading again after a rollback.** Visits made under 1.0 were not stored as visits, so used idle links could expire at once. While 1.0 is still running, just before the upgrade, restore them from the recorded clicks:

```sql
UPDATE links l SET last_visited_at = c.latest
FROM (SELECT link_id, max(clicked_at) AS latest FROM click_events GROUP BY link_id) c
WHERE c.link_id = l.id AND l.idle_expiry_days IS NOT NULL
  AND c.latest > COALESCE(l.last_visited_at, l.created_at);
```

Dropped clicks are missing from this. The statement may also need a longer time on a large click table, so run it from a database prompt.

**Removing the schema changes** is not needed. The unused index costs a little on each create. If it causes trouble, drop it by hand; the service still works, and a later migration must then recreate it.

## Task breakdown

### Bugfix

- T-1: Add a regression test, named after the reported bug, that fails on the released code. Covers CR-44. No dependencies.
- T-2: Return the fragment from `UrlPolicy`, compare it in the duplicate query, and update `CreateLinkTest.returnsDuplicate` and the wording and cases of `UrlPolicyTest.normalizes`. Covers CR-1 to CR-3; depends on T-1.
- T-3: Add migration V5 and the query-plan test. Covers CR-1, CR-37, R-2; depends on T-2.
- T-4: Add a test that fills a database at V4 as 1.0 would, upgrades it, and checks links, clicks and fragments. Include links inserted in 1.0's way after the upgrade. Covers CR-4, CR-5, CR-40, CR-45; depends on T-3.

### Refactor

- T-5: Introduce `LinkState` and use it for redirects, details and the duplicate check. Remove `Link.status(now)`. Edit no existing test. Covers CR-6, CR-7; depends on T-4.
- T-6: Add tests for the expiry boundary and for agreement between the three uses. Covers CR-6, R-3; depends on T-5.
- T-7: Run the load test on this build and keep the "before" figures. Covers CR-47; depends on T-6.

### Enhancement

- T-8: Add migration V6 and the lock-timeout test. Covers CR-10, CR-37, R-4; depends on T-5.
- T-9: Add the grace-period setting with validation, and update `TestProperties`. Covers CR-18; depends on T-5.
- T-10: Extend `LinkState` with the idle deadline, stop time and grace period. Covers CR-14, CR-17, CR-19, CR-20, CR-22, CR-25; depends on T-8, T-9.
- T-11: Accept, validate and store `idleExpiryDays`. Covers CR-8 to CR-10, CR-13, R-12; depends on T-10.
- T-12: Add the idempotency marker. Covers CR-11, CR-12, R-10; depends on T-8, T-11.
- T-13: Add the response fields. Covers CR-23, CR-24, CR-26, CR-27; depends on T-10, T-11.
- T-14: Add `VisitTracker`, and record visits in the redirect before clicks. Covers CR-15, CR-28, CR-29, CR-36; depends on T-10.
- T-15: Add `VisitWriter` with the margin, retries and metrics. Covers CR-16, CR-17, CR-21, CR-30, CR-32 to CR-34; depends on T-14.
- T-16: Drain clicks and visits in parallel at shutdown. Covers CR-31, R-9; depends on T-15.
- T-17: Update the contract, its test copy and the annotations, including the 400 responses and the `OpenApiExportTest` check for the new field's type. Covers CR-43, CR-48; depends on T-13.

### Verification

- T-18: Test idle expiry with two instances: visits out of order, blocked storage, a crash, and a visit competing with a new create. Covers CR-16, CR-20, CR-21, CR-30, CR-32, CR-34; depends on T-16.
- T-19: Test the paths that the firewall rejects, and malformed codes that it accepts, on every operation with a code. Covers CR-41, CR-42; depends on T-17.
- T-20: Extend the upgrade test with idempotency records, the idle columns, and one million links and clicks. Covers CR-10, CR-12, CR-38, CR-45, R-1; depends on T-4, T-12.
- T-21: Run the released 1.0 build beside 1.1 on an upgraded database, then roll back to it. If `mvn verify` cannot include the 1.0 build, record this as a manual check, and run 1.0's SQL statements in an automated test. Covers CR-39, CR-40, R-13; depends on T-16, T-20.
- T-22: Run the load test with idle links and report the before and after figures. Covers CR-35, CR-47, R-11; depends on T-7, T-16.
- T-23: Extend `TraceabilityTest` to the CR ids and any new mitigations, and run `mvn verify`. Covers CR-46; depends on T-18 to T-20.

### Docs

- T-24: Update both READMEs with the fragment rule, idle expiry, the setting and the 400 and 404 rules, and run the examples against `docker compose up`. Covers CR-43, CR-49; depends on T-17.
- T-25: Update the operations guide with early expiry, crash losses, the grace period, new metrics and alerts, V5 and V6, the upgrade order and rollback. Covers CR-50; depends on T-21, T-22.
- T-26: Update the architecture document, including the differences listed above, and set the version to 1.1.0 wherever it is written. Depends on T-23.