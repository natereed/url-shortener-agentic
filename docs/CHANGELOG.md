# Changelog

## 1.2.0

This version lets operators of the service stop harmful links, and undo it. Until an operator blocks something,
links behave as in 1.1. To upgrade, read
[Upgrading from 1.1 to 1.2](operations.md#upgrading-from-11-to-12) first.

### What you will notice

**API clients**

- An operator can block a link that you own, or everything your API key creates. The link's details then show the
  new `status` value **`blocked`**. If your client accepts only `active`, `expired` and `deleted`, change it
  before the upgrade.
- A 410 can now also mean that a link is blocked. The response itself is unchanged and does not say so.
- Creating a link for a URL whose link is blocked returns that link with 200, although it does not redirect. A
  blocked key's new links do not redirect either. The create response shows neither; the link's details do.
- You need to send nothing new, and nothing else changes in the existing operations. The new problem type
  `key-not-found` is only used by the operator API.
- Paths under `/api/v1/operator` now need an operator key. With an API key they give 401 instead of 404.

**Visitors** get the same 410 for a blocked link as for an expired or deleted one.

**Operators**

- There is a new [operator API](README.md#operator-api) and a [runbook](operations.md#a-harmful-link-is-reported)
  for reported links. Blocking no longer needs access to the database.
- Nobody can block anything until you configure `SHORTENER_OPERATOR_KEYS`. Restrict `/api/v1/operator` at the
  proxy.
- One migration runs at the first start. Requests can pause for a few seconds if the database is busy.
- **1.1 ignores blocks.** Do not rely on one until every instance runs 1.2, and stop blocked links
  [before you roll back](operations.md#rolling-back-to-11).
- After a restore from a backup, repeat the blocks made since. They are in the logs.

### Added

- **Blocking and unblocking** of one link by its code, or of everything an API key has created and will create, by
  the key's name.
  - A block applies on all 1.2 instances as soon as it is confirmed, without a restart.
  - Link blocks and key blocks are independent. A key block stays when the key is replaced or revoked.
  - After the last block is removed, a link redirects again, unless it was deleted, its `expiresAt` has passed or it
    had already expired when it was blocked. A link with idle expiry gets a full new idle period.
- **Records.** Each action needs a reason, and is kept with its time and the operator key's name. Operators see
  the records when they look up a link or key.
- **Operator keys**, separate from API keys. The setting is `SHORTENER_OPERATOR_KEYS`, empty by default. The
  service does not start if one of them is also an API key.
- The setting `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` (default `60s`) limits how long unblocking an API key may take.
- The log lines `Block confirmed` and `Unblock confirmed`. There are no new metrics; blocked links count as `gone`.
- Migration V7 adds `blocked_at` to `links` and `api_keys`, and the table `block_records`. It gives up if it has to
  wait more than 2 seconds for either table, and runs again when you start the service again.

### Fixed

- **Documentation:** `compose.yaml` is in the `service/` folder, not in the repository's root. The Maven commands
  must run there too.

### What it does not protect against

These are deliberate limits:

- **Harmful links that nobody has reported.** The service does not check destinations or compare them with lists of
  known bad sites. A link works until an operator blocks it.
- **The same site under another link.** A block covers a link or an API key, not a URL or a site. Another key can
  shorten the same URL again. After a link block, so can the same key, with an alias or a slightly different URL,
  or without either once the blocked link is deleted or its `expiresAt` has passed. Blocking the key stops all of
  that key's links, but not those of a new key name given to the same client.
- **Requests in progress.** A redirect that was already being answered when a block is confirmed can still succeed.
- **Curious visitors and guessed codes.** Links are still public, and visitors are not shown where a link leads
  before they follow it.
- **Misuse by an operator.** One operator key can block or unblock anything, without a second approval or a rate
  limit. Records show which key was used, not who used it.
- **Surprised owners.** The service does not notify them, and the API does not tell them the reason.

### Statements in the documents that no longer hold

`requirements.md` and `architecture.md` still describe 1.0. These tables list what 1.2 replaces, in addition to
[the list for 1.1](#statements-in-the-10-documents-that-no-longer-hold) below. Where both have an entry, the one
here is the current one for blocked links.

#### requirements.md

| Statement | In the document | In 1.2 |
|---|---|---|
| Terms, "Active link" | A link that is neither deleted nor expired | It must also not be blocked, itself or through its key |
| FR-10 | A create without an alias returns the key's active link for the same URL | It also returns a blocked link that would be active without the block |
| FR-11 | An expired link is never a duplicate | A blocked link whose idle deadline passed **during** the block is one. A link that had expired before the block, or whose `expiresAt` has passed, is not |
| FR-28, FR-29 | 410 is for expired and deleted links | Also for blocked links, with the same response |
| FR-32 | The details show whether a link is active, expired or deleted | Or blocked. The order of precedence is deleted, blocked, expired |
| FR-50 | Every `/api/v1` endpoint requires an API key in `X-API-Key` | Those under `/api/v1/operator` require an operator key in `X-Operator-Key` instead, and do not accept an API key |
| Constraints, "API" | The contract may add fields, headers or error responses to the five requested operations | It also has six new operations, and a new value for `status` |
| Out of scope, "Operations beyond the five requested" | Not included | Blocking, unblocking and looking up blocks are included, for operators only. Listing, editing and restoring links are still not |

#### architecture.md

| Section | In the document | In 1.2 |
|---|---|---|
| Introduction | An instance holds only rate-limit buckets and unwritten clicks in memory | Also the hashes of the operator keys, which are not in the database |
| Introduction, diagram | Requests pass the rate limit or API key check | Operator requests pass an operator key check instead, and no rate limit |
| Components, table | Main types of `api`, `links` and `security` | `api` also has `OperatorController`, `links` has `BlockService` and `BlockRepository`, and `security` has `OperatorKeys` and `OperatorKeyFilter` |
| API keys | Short or repeated keys stop startup | So does an operator key that is also an API key, even if `SHORTENER_API_KEYS` is empty. `ApiKeyProvisioner` checks this |
| Security filter chains | `/api/v1/**` requires an API key, and everything else is public | A separate chain comes first and requires an operator key for `/api/v1/operator/**` |
| Default configuration | Settings and defaults | Also the operator keys (none) and the time limit for unblocking a key (60 s) |
| Observability, Logs | Log codes and destination hosts only | Block and unblock lines also have the operator key's name. The reason is never logged |
| Migrations | V1 to V4 | Also V7 (blocks), after V5 and V6 from 1.1 |
| Data model | Tables `api_keys` and `links` | Both have a new nullable column `blocked_at` (`timestamptz`), which is set while a block is in force. In `links`, `last_visited_at` from 1.1 is also set when a block is removed |
| Data model | Four tables | Also `block_records`, with one row for each successful action: `id`, `link_id` or `api_key_id`, `action`, `operator_name`, `reason`, `recorded_at` and `changed`. Rows are never changed or deleted |
| Create, step 8.2 | Looks for an active link | Looks for one that is active or would be without its blocks |
| Redirect, step 3 | Reads only the link | The same query also reads whether the link's key is blocked |
| Redirect, step 4 | Deleted or expired gives 410 | So does blocked |
| Details and delete | The status is `deleted`, `expired` or `active`, in that order | `deleted`, `blocked`, `expired` or `active`, in that order |
| Trade-offs, "No redirect cache" | One indexed read per redirect, so that deletion takes effect at once | Usually also a primary-key read of `api_keys` in the same query. Blocks rely on there being no cache as well |
| Failure modes, "The database is down" | Management requests get 503 rather than 401, because authentication needs the database | Operator keys are checked in memory, so an invalid one still gets 401 and a valid one gets 503 |
| Failure modes, "A client retries a create" | Without an `Idempotency-Key` or alias, the client gets the existing active link | Or the existing blocked link |
| Scaling, "Within one region" | Replicas and caches for redirects would delay the effect of deletion | They would delay blocks too, so a confirmed block would no longer be in force at once |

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
