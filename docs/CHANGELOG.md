# Changelog

## 1.1.0

This version fixes short links that led to the wrong section of a page, and adds links that expire when
nobody uses them. To upgrade, read
[Upgrading from 1.0 to 1.1](operations.md#upgrading-from-10-to-11) first.

### What you will notice

**API clients**

- URLs that differ only in the fragment now get different links. Where 1.0 answered 200 with an existing
  link, 1.1 can answer 201 with a new code.
- You can send `idleExpiryDays` when you create a link. 1.0 ignored this field, so if you already send it,
  it now takes effect, and an invalid value gives 400.
- Links with idle expiry have two more fields in their responses. Responses for all other links have the
  same fields as before.
- `expired` and 410 can now also mean that a link was not used.
- Nothing else in the requests or responses changes, and existing links keep working as they are.

**Operators**

- Two migrations run at the first start. On a large `links` table, V5 blocks creates and deletes for a
  while and can exceed the default database timeout.
- One new setting, four new metrics and one new alert to add.
- `SHORTENER_CLICK_DRAIN_LIMIT` above 35 s no longer has an effect by itself. Spring's own shutdown limit
  now applies to it; see the [deployment checklist](operations.md#deployment-checklist).

### Fixed

- **Links that differ only in their fragment.** After a client had shortened `/guide#install`, the same API
  key got that same link for `/guide#troubleshooting`, so visitors landed on the wrong section. The
  duplicate check now compares the fragment exactly as submitted. An empty fragment (`/guide#`) also
  differs from none.
  - This includes links that 1.0 created.
  - Mix-ups from the past are not repaired. Shorten the affected URL again, without the old
    `Idempotency-Key`: a retry with it still returns the old response until its record expires (24 hours
    by default).
  - Migration V5 adds an index that keeps the check fast for pages with many fragments.

### Changed

- **One rule for a link's state** (refactoring). Redirects, link details and the duplicate check used two
  copies of the rule for active, expired and deleted links. They now share one, `LinkState`, which the
  database evaluates. Responses do not change.
- **Documentation of unsafe paths.** The API contract said that every malformed code gets 404. It now also
  lists the 400 `malformed-request` that a path with, for example, an encoded slash (`/a%2Fb`) already got
  in 1.0.

### Added

- **Idle expiry.** A link created with `idleExpiryDays` (1 to 365) expires after that many days without a
  visit. Its responses show `idleExpiryDays` and `idleExpiresAt`. See the
  [README](README.md#idle-expiry).
  - The setting `SHORTENER_IDLE_EXPIRY_GRACE_PERIOD` (default `10m`) is how long such a link still works
    after its deadline, so that visits that are stored late still count.
  - The metrics are `shortener_visits_waiting`, `shortener_visits_oldest_age_seconds`,
    `shortener_visits_stored_total` and `shortener_visits_rejected_total`.
  - Migration V6 adds the columns. It gives up if it has to wait more than 2 seconds for the `links` or
    `idempotency_keys` table, and runs again when you start the service again.
  - Wait until every instance runs 1.1 before you use it.

### Known limits

- A link in use can expire early if visits cannot be stored for about as long as the grace period. See
  [operations.md](operations.md#how-links-in-use-can-expire-early).
- The idle setting of an existing link cannot be changed. If you shorten a URL that already has an active
  link, you get that link with its own setting, even if you asked for another one.
### Statements in the 1.0 documents that no longer hold

`requirements.md` and `architecture.md` still describe 1.0. Everything in them that is not listed here
still applies.

#### requirements.md

| Statement | In 1.0 | In 1.1 |
|---|---|---|
| Terms, "Active link" | A link is expired once the time reaches its `expiresAt` | It is also expired once its idle deadline and the grace period have passed |
| FR-1 | A create returns five fields. `expiresAt` is `null` if the link never expires | A link with idle expiry also has `idleExpiryDays` and `idleExpiresAt`. `expiresAt` is `null` if the link has no **fixed** expiry; it may still expire through lack of use |
| FR-9 | Without `expiresAt` and a configured default, a link never expires | It can still expire through lack of use if it has `idleExpiryDays` |
| FR-10; Terms, "Normalized URL" | A duplicate has the same normalized URL | It must also have the same fragment |
| FR-11 | Another key's link, one with an alias, and an expired or deleted one are never duplicates | Nor is a link with a different fragment, or one that expired through lack of use |
| FR-16 | The fragment is removed for the comparison | The fragment is compared exactly as submitted. The rest of the rule is unchanged |
| FR-18 | Reusing an `Idempotency-Key` with a different body gives 422 | `idleExpiryDays` counts as part of the body. Exception: if 1.0 stored the response, a different `idleExpiryDays` gets the original response |
| FR-28 | 410 for an expired link | Includes links that expired through lack of use. During the grace period they still redirect |
| NFR-13 | Shutdown drains the click queue within a configurable limit | It also stores waiting visits, at the same time and within the same limit. Unstored visits are logged but not counted. Above 35 s, the limit also needs Spring's shutdown limit to be raised |
| Assumptions, "An explicit `null` counts as absent" | For `alias` and `expiresAt` | Also for `idleExpiryDays` |
| Assumptions, "Some click loss is acceptable" | A crash loses the clicks in memory | It also loses visits not yet stored, so a link in use can expire early |
| Open question 1 | A duplicate request with a different `expiresAt` leaves the existing link unchanged | The same applies to a different `idleExpiryDays` |
| Open question 2 | URLs that differ only in the fragment share a link | They do not |
| Out of scope, "Refreshing a link's expiry when it is used" | Not included | Included, for links with `idleExpiryDays` |

These were already inexact in 1.0. The behaviour has not changed:

| Statement | What holds |
|---|---|
| FR-27, FR-35: 404 for a code that does not exist | A path that is rejected as unsafe, such as `/a%2Fb`, gets 400 `malformed-request` |
| FR-50: 401 without a valid API key | An unsafe path gets 400 before the key is checked |

#### architecture.md

| Section | In 1.0 | In 1.1 |
|---|---|---|
| Introduction and diagram | An instance holds only rate-limit buckets and unwritten clicks in memory. One batch writer | It also holds the latest unstored visit of each link with idle expiry, and a second writer stores them |
| Components, table | Main types of `links` and `config` | `links` also has `LinkState` (the state rule), `VisitTracker`, `VisitWriter`, `JdbcVisitStore` and `VisitMetrics`. `config` also has `BackgroundWriter`, the shutdown behaviour that both writers share |
| Default configuration | Settings and defaults | Also the idle-expiry grace period, 10 minutes. The drain limit covers visits as well as clicks |
| Observability, Metrics | Five metrics | Also the four `shortener_visits_…` metrics listed above |
| Migrations | V1 to V4 | Also V5 (index) and V6 (idle-expiry columns) |
| Data model, `links` | `expires_at` is null if the link never expires | It is null if the link has no fixed expiry. New nullable columns: `idle_expiry_days` (`smallint`, 1 to 365) and `last_visited_at` (`timestamptz`) |
| Data model, `links` | `links_dedupe_idx` serves the duplicate check | `links_dedupe_fragment_idx` is made for it: key, hash, fragment and `id`, with the same condition. The old index stays for 1.0 instances. `normalized_url_hash` still leaves out the fragment |
| Data model, `idempotency_keys` | Six columns | Two more, both nullable. `idle_expiry_days` (`smallint`) is the submitted value, or 0 for none. It counts only if `idle_expiry_days_valid_for` (`timestamptz`) equals the record's `expires_at`. 1.0 sets neither column, so a value left from an expired record that 1.0 replaced is ignored |
| Create, step 3 | The fingerprint covers `url`, `alias` and `expiresAt` | Unchanged, but `idleExpiryDays` is stored and compared next to it |
| Create, step 4 | Checks the URL, alias and expiry | Also checks `idleExpiryDays` |
| Create, step 5 | A matching fingerprint returns the stored response | `idleExpiryDays` must match too, unless 1.0 wrote the record |
| Create, step 8.2 | Looks for an active link with the same key and hash | Also with the same fragment. The lock in step 8.1 still leaves it out, so 1.0 and 1.1 exclude each other |
| Redirect, steps 3 and 4 | Reads the link, then decides whether it has expired | Takes the time first, and the query returns the link's state at that time, including idle expiry |
| Redirect, step 5 | A `GET` records a click | For a link with idle expiry it first notes the visit, independently of the click |
| Redirect, background writing | One writer thread, for clicks | A second thread stores visits every second, in groups of up to 500 links. It retries without limit and skips locked links |
| Details and delete | Details derives the status | `LinkState` decides it, for redirects and the duplicate check too |
| Trade-offs, "Soft delete" | Every active-link query must check `deleted_at` | Every such query must use `LinkState` |
| Failure modes, "The database is slow" | Clicks collect in the queue | Visits to links with idle expiry also wait in memory, one entry per link and without a limit |
| Failure modes, "The database is down" | Each batch is dropped after three attempts | True for clicks. Visits are kept until they can be stored |
| Failure modes, "An instance crashes" | Queued clicks are lost | Unstored visits are lost too |
| Failure modes, "An instance shuts down normally" | The click writer drains for up to 30 seconds | Both writers drain at the same time. Spring's 35-second phase limit now cuts them off, which it did not do in 1.0 |
| Failure modes, "A client retries a create" | A different body gives 422 | See FR-18 above |

These were already out of date in 1.0:

| Section | What holds |
|---|---|
| Dependency rules | `redirects` also uses `api` and `security`. The no-op `ClickRecorder` no longer exists |
| Default configuration | An instance also runs at most 10 creates at once (`SHORTENER_CREATE_MAX_CONCURRENT`), and at most 2 statistics requests per key |
| Redirect, step 2 | A code with an impossible shape gets 404, unless the path was already rejected as unsafe with 400 |

## 1.0.0

First release.
