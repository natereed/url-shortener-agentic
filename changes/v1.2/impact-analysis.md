# Impact analysis: URL shortener 1.2

This analysis is based on reading the baseline code. Nothing was built, run or measured for it. Points that rest on expected PostgreSQL or Spring behaviour are under Risks, each with a test that settles it.

**Main conclusions**

- **Blocking is state in the database.** `links` and `api_keys` each get a nullable `blocked_at`. Every redirect already reads its link from the database without a cache, so a committed block is in force on every 1.2 instance at once (SR-13).
- **One rule changes.** `LinkState` gains `BLOCKED`. The redirect controller needs no edit, because it answers 410 for every state except `ACTIVE`.
- **Blocking a key updates one row,** however many links it has. Unblocking a key can be slower, because it restarts the idle period of the key's idle links (SR-7).
- **Operators get their own API,** security chain, header and credentials. No operator credential is stored in the database.
- **A redirect costs one more primary-key lookup,** in the same query.

## Impacted components

### Code

| Component | Change | Requirements |
|---|---|---|
| `LinkState` (`service/src/main/java/com/example/shortener/links/LinkState.java:16`, `service/src/main/java/com/example/shortener/links/LinkState.java:27`) | New state `BLOCKED`, after `DELETED` and before `EXPIRED`. New expression for "unexpired, not counting blocked time" | SR-1 to SR-7, SR-10 to SR-12 |
| `LinkRepository.FIND_ACTIVE_DUPLICATE` (`service/src/main/java/com/example/shortener/links/LinkRepository.java:27`) | Compares with `ACTIVE` today (`service/src/main/java/com/example/shortener/links/LinkRepository.java:33`). Must also match blocked, unexpired links | SR-12 |
| `LinkRepository` column list (`service/src/main/java/com/example/shortener/links/LinkRepository.java:18`) | No edit, but the state it selects now depends on `api_keys`. The insert returns the same columns (`service/src/main/java/com/example/shortener/links/LinkRepository.java:83`), so the rule must also work in `RETURNING` | SR-2, SR-3 |
| `JdbcVisitStore` (`service/src/main/java/com/example/shortener/links/JdbcVisitStore.java:32`, `service/src/main/java/com/example/shortener/links/JdbcVisitStore.java:61`) | No edit. It stores visits only for `ACTIVE` links, so it now discards visits still waiting when a link is blocked. This is harmless; see Data flows | SR-7 |
| `LinkDetailsResponse` (`service/src/main/java/com/example/shortener/api/LinkDetailsResponse.java:13`) | New allowed value and description. The value itself comes from the enum name (`service/src/main/java/com/example/shortener/api/LinkDetailsResponse.java:25`) | SR-11, SR-23 |
| `SecurityConfig` (`service/src/main/java/com/example/shortener/security/SecurityConfig.java:29`) | A third filter chain, ahead of the management chain, which claims all of `/api/v1/**` (`service/src/main/java/com/example/shortener/security/SecurityConfig.java:32`) | SR-8 |
| `ApiKeys` (`service/src/main/java/com/example/shortener/security/ApiKeys.java:12`) | Its parsing is reused for operator keys. The variable name in its errors is fixed (`service/src/main/java/com/example/shortener/security/ApiKeys.java:48`) and must become a parameter | SR-9 |
| `ApiKeyProvisioner` (`service/src/main/java/com/example/shortener/security/ApiKeyProvisioner.java:33`) | After provisioning, refuses to start if an operator key's hash is in `api_keys`. This must also run when the API key list is empty, where the method now returns early (`service/src/main/java/com/example/shortener/security/ApiKeyProvisioner.java:36`) | SR-8, SR-19 |
| `ShortenerProperties` (`service/src/main/java/com/example/shortener/config/ShortenerProperties.java:14`) | New `operator` group. Its `toString` must hide the keys, as `Database` does (`service/src/main/java/com/example/shortener/config/ShortenerProperties.java:117`) | SR-9, SR-19 |
| `LinkException` and `Problems` (`service/src/main/java/com/example/shortener/links/LinkException.java:6`, `service/src/main/java/com/example/shortener/api/Problems.java:39`) | New reason for an unknown key name | SR-16 |
| `ProblemType` (`service/src/main/java/com/example/shortener/api/ProblemType.java:4`) | New type `key-not-found`. The 401 detail names `X-API-Key` (`service/src/main/java/com/example/shortener/api/ProblemType.java:7`), so the operator chain supplies its own detail | SR-8, SR-16 |
| `OpenApiConfig` (`service/src/main/java/com/example/shortener/api/OpenApiConfig.java:94`) | New security scheme, tag, responses and text | SR-23 |
| New: `Operator`, `BlockService`, `BlockRepository` in `links`; `OperatorController` in `api`; `OperatorKeys`, `OperatorKeyFilter` in `security` | The feature itself | SR-1 to SR-9, SR-13 to SR-17 |

### API operations

| Operation | Effect | Requirements |
|---|---|---|
| `GET /{code}` and `HEAD /{code}` | A blocked link gets the existing 410 (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:100`) and counts as `gone` | SR-10 |
| `GET /api/v1/links/{code}` | New `status` value (`openapi.yaml:856`) | SR-11, SR-23 |
| `POST /api/v1/links` | The duplicate rule includes blocked links (`openapi.yaml:63`) | SR-3, SR-12 |
| `DELETE /api/v1/links/{code}` and `/stats` | No change in behaviour | Unchanged behaviour |
| Six new operator operations | Block, unblock and look up, for links and for keys. See Design | SR-1, SR-2, SR-5, SR-8, SR-15 to SR-17 |

### Tables and indexes

| Object | Change | Requirements |
|---|---|---|
| `links` (`service/src/main/resources/db/migration/V2__create_links.sql:5`) | `blocked_at timestamptz`, nullable | SR-1, SR-18 |
| `links.last_visited_at` (`service/src/main/resources/db/migration/V6__add_idle_expiry.sql:22`) | Unblocking also sets it, to restart the idle period. Its comment (`service/src/main/resources/db/migration/V6__add_idle_expiry.sql:28`) must be replaced by the new migration | SR-7 |
| `api_keys` (`service/src/main/resources/db/migration/V1__create_api_keys.sql:1`) | `blocked_at timestamptz`, nullable | SR-2, SR-4, SR-18 |
| New `block_records` | One row per successful action, with an index for each kind of target | SR-14, SR-17 |
| `links_dedupe_fragment_idx` (`service/src/main/resources/db/migration/V5__index_link_fragments.sql:6`) | Unchanged. Blocked links are not deleted, so they stay in it | SR-12 |

### Settings, build and tests

- **New settings:** `SHORTENER_OPERATOR_KEYS` (`name:key` entries, empty by default) and `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` (default `60s`), in `service/src/main/resources/application.yaml:4`.
- **Local setup:** a labelled development operator key next to the API key (`service/compose.yaml:32`), so that the runbook can be tried locally.
- **`TestProperties`** calls the configuration constructor (`service/src/test/java/com/example/shortener/TestProperties.java:34`).
- **`OpenApiExportTest`** lists exactly five operations (`service/src/test/java/com/example/shortener/OpenApiExportTest.java:64`) and does not compare the `status` values. Both need extending.
- **`LinkStateTest`** expects a duplicate match only for active links (`service/src/test/java/com/example/shortener/links/LinkStateTest.java:72`).
- **`TraceabilityTest`** fixes the number of mitigations (`service/src/test/java/com/example/shortener/TraceabilityTest.java:24`) and does not know SR or RK ids (`service/src/test/java/com/example/shortener/TraceabilityTest.java:27`).
- **Version 1.1.0** is written in `service/pom.xml:15`, `service/Dockerfile:7`, `service/Dockerfile:18`, `service/src/main/java/com/example/shortener/api/OpenApiConfig.java:46`, `openapi.yaml:4`, `service/src/test/resources/contract/openapi.yaml:4` and `docs/README.md:60`.

### Documentation

| Place | Change | Requirements |
|---|---|---|
| `docs/operations.md:408` | Runbook procedure for a reported link, and for undoing a mistake | SR-20, SR-21 |
| `docs/operations.md:226` and `docs/operations.md:279` | Upgrade from 1.1 and rollback to 1.1 | SR-22 |
| `docs/operations.md:164` | Restoring a backup forgets later blocks | SR-20 |
| `docs/operations.md:26` | Restrict the operator paths at the proxy | SR-8 |
| `docs/operations.md:76` | Rejected visits can now also mean that the link was blocked | SR-7 |
| `docs/README.md:333` | The `blocked` status | SR-23 |
| `docs/README.md:171` | Revoking a key leaves its links working. Point to key blocks | SR-20 |
| `threat-model.md:387` | R-1 says that takedowns need the database. This is no longer true | SR-1 |

### Related, but not affected

- **API key provisioning.** Rotation and revocation set only `key_hash` and `revoked_at` (`service/src/main/java/com/example/shortener/security/ApiKeyRepository.java:55`, `service/src/main/java/com/example/shortener/security/ApiKeyRepository.java:37`). A name's row is never deleted, so a key block survives both, on 1.1 too (SR-4).
- **`ApiKeyFilter`.** It checks only revocation (`service/src/main/java/com/example/shortener/security/ApiKeyFilter.java:48`), so a blocked key still authenticates.
- **`ApiKeyLimitFilter`.** It casts the caller to `Owner` (`service/src/main/java/com/example/shortener/ratelimit/ApiKeyLimitFilter.java:25`), so the operator chain must not use it.
- **Idempotent retries.** They replay a stored body before any duplicate check (`service/src/main/java/com/example/shortener/links/LinkService.java:149`), and that body has no status.
- **Aliases.** A blocked link keeps its row, so the unique code constraint still gives 409.
- **Deletion** works in any state (`service/src/main/java/com/example/shortener/links/LinkRepository.java:99`).
- **Statistics** use only the link's id and code (`service/src/main/java/com/example/shortener/analytics/StatsService.java:55`).
- **Clicks.** Only a 302 records one.

### Where the architecture document and the code differ

- It says that details derive the status (`architecture.md:244`). In the code, `LinkState` decides it for redirects, details, duplicates and visits.
- It lists migrations only up to V4 (`architecture.md:115`). The code has V6, so this change is V7.
- It describes the redirect as reading the link and then choosing the outcome (`architecture.md:219`). The query already returns the outcome.

## Data flows

### Redirect

| Step | Before | After |
|---|---|---|
| Read the link by code | One query on `links` | Same query, which also looks up the owner's `blocked_at` |
| Decide the state | Deleted, expired, active | Deleted, **blocked**, expired, active |
| Not active | 410, counted as `gone` | Same code path and same response |

### Create

- **Duplicate check, before:** matches the key's active link.
- **Duplicate check, after:** matches the key's link that is active, or would be if it were not blocked. A blocked match returns 200 and creates nothing (SR-12).
- **Insert:** unchanged. A blocked key's new link is blocked from the start, because its state is read through the key (SR-3).

### Block (new)

1. The operator chain checks the credential in memory. Without a valid one, the answer is 401 before the body, code or name is looked at (SR-8).
2. The reason is validated (SR-15).
3. In one transaction with a 5-second limit:
   - set `blocked_at` on the link or key, keeping an earlier value
   - answer 404 if no row matches (SR-16)
   - insert the record (SR-14).
4. After the commit, write a log line and answer 200. This is the confirmation (SR-13).

### Unblock (new)

Same steps, but the transaction first restarts idle periods and then clears `blocked_at`. If the target was not blocked, only the record is written.

**The restart rule.** Let `B` be the earlier of the link's and the key's `blocked_at`. Removing either block sets `last_visited_at` to the time of the action for each affected idle link that had not idled out at `B`.

- It applies even if the other block stays. Otherwise a link blocked on Monday, whose key is blocked on Friday, could seem to have idled out before Friday once the link block is gone.
- A link that had idled out at `B` is left alone and stays expired (SR-5).
- A fixed `expiresAt` keeps running during a block.

### Visits

- **Before:** a waiting visit is stored if the link will still be active 5 seconds later (`service/src/main/java/com/example/shortener/links/JdbcVisitStore.java:25`).
- **After:** the same, so a visit still waiting when the block commits is discarded. Nothing is lost: a link that had not idled out at `B` gets a full new period when it is unblocked.

### Details

- **Before:** `active`, `expired` or `deleted`.
- **After:** also `blocked`. `idleExpiresAt` still shows the last deadline, which can pass while the link is blocked.

## Compatibility

### Existing clients

- They need to send nothing new. The only new value they can receive is `status: blocked`. A client that treats `status` as a closed list may fail on it, so the changelog must announce it.
- `key-not-found` joins the published list of problem types, but only operator operations return it.
- `X-API-Key` never opens an operator operation, and the operator header never opens an owner operation.

### Existing rows

V7 adds nullable columns without defaults, so no row is rewritten and nothing is blocked (SR-18).

### 1.1 and 1.2 side by side

1.1 names its columns in every statement, so it can read and write the upgraded tables. It ignores `blocked_at`.

| Order of requests | Result |
|---|---|
| Block confirmed on 1.2, then a redirect on 1.1 | **302.** See Accepted gaps |
| Block confirmed on 1.2, then details on 1.1 | `active`. 1.2 shows `blocked` |
| Operator request reaches 1.1 | 401 without an API key, or 404 `not-found` with one. Never a success, so it cannot be mistaken for a confirmation |
| Key blocked on 1.2, then a create by that key on 1.1 | The link is blocked on 1.2 at once |
| Link blocked on 1.2, then a duplicate create on 1.1 | Returns the blocked link with 200, as on 1.2, unless the next row applies |
| Idle link blocked, its deadline passes, then a duplicate create on 1.1 | 1.1 sees an expired link and creates a second one, which redirects. See Accepted gaps |
| The same, followed by a duplicate create on 1.2 | Returns the oldest match, which is the blocked link |
| Both versions create the same URL at once | One link. The lock is unchanged (`service/src/main/java/com/example/shortener/links/LinkRepository.java:112`) |
| Link blocked on 1.2, then visited on 1.1 | 1.1 stores the visit. This only moves the idle deadline later, and 1.2 still answers 410 |
| Unblocked on 1.2, then a redirect on 1.1 | 302. 1.1 reads the restarted period, because it is in `last_visited_at` |
| Unblocked on 1.2, then 1.1 stores an older visit | No effect. Only later visits are stored (`service/src/main/java/com/example/shortener/links/JdbcVisitStore.java:37`) |
| Blocked link deleted on 1.1 | `deleted` on both, also after an unblock |
| Create on one version, idempotent retry on the other | The original response, blocked or not |
| 1.1 restarts after V7 | It keeps key blocks when it provisions keys. Flyway should accept the newer migration, as it did for 1.0 |

**While V7 runs,** it needs brief exclusive locks on `links` and then `api_keys`. Requests on 1.1 can pause behind each for up to 2 seconds, and some may get 503. V6 had the same effect (`docs/operations.md:237`).

## Design

### The state rule

```sql
CASE WHEN deleted_at IS NOT NULL THEN 'DELETED'
     WHEN blocked_at IS NOT NULL
       OR (SELECT k.blocked_at FROM api_keys k WHERE k.id = links.api_key_id) IS NOT NULL THEN 'BLOCKED'
     WHEN expires_at <= :now THEN 'EXPIRED'
     WHEN <idle deadline> <= :nowLessGrace THEN 'EXPIRED'
     ELSE 'ACTIVE' END
```

- **A subquery, not a join,** because the same text is used in `SELECT`, `WHERE`, `RETURNING` and a locking read. A join would also lock the key's row in the visit writer.
- **Blocked is a yes or no,** not a comparison with the clock, so clock differences between instances cannot delay a block.
- **For duplicates and unblocking,** `LinkState` gets a second expression: not past `expires_at`, and not idled out at the earlier of now and `B`.

### What a redirect costs

- One more lookup by primary key in `api_keys`, a small table that should stay in memory. There is no extra round trip, connection or lock.
- Deleted links and links with a link block skip the lookup.
- 1.1 measured a p95 of about 3 ms against a target of 50 ms (`changes/v1.1/release.json:32`). I expect no measurable change, and the load test must confirm it.

### Migration V7

1. Set a 2-second lock timeout, as V6 does (`service/src/main/resources/db/migration/V6__add_idle_expiry.sql:6`).
2. Add `blocked_at` to `links`, then to `api_keys`. A create uses the tables in this order, so the two cannot deadlock.
3. Create `block_records`: target link or key (exactly one), action, operator name, reason, time, and whether the action changed anything.

It builds no index on existing tables, so its duration does not depend on their size.

### Operator API

The contract stage settles the names. The proposal:

| Operation | Input |
|---|---|
| `POST /api/v1/operator/links/block` and `/unblock` | `code`, `reason` |
| `POST /api/v1/operator/keys/block` and `/unblock` | `name`, `reason` |
| `GET /api/v1/operator/links` | `?code=` |
| `GET /api/v1/operator/keys` | `?name=` |

- **Targets are not in the path.** Key names may contain dots (`service/src/main/java/com/example/shortener/security/ApiKeys.java:16`), so a key can be named `..`, which cannot be sent as a path segment.
- **Every success returns the same body as the lookup:** which blocks apply, the owning key's name, the link's status and all records, newest first.
- **The log line** has the action, target and operator name, but not the reason, which may contain URLs or personal data.

### Operator credentials

- **Header:** `X-Operator-Key`. The format is the same as for API keys: a name, and at least 32 characters.
- **Storage:** each instance keeps SHA-256 hashes in memory, read from its configuration. An empty list means that nobody is an operator, and a warning is logged (SR-19).
- **Refusals cost no query,** so a flood of invalid credentials does not compete with redirects.
- **Records store the operator's name as text,** so they outlive the credential.

### Unblocking a key

1. Lock the key's row with `FOR NO KEY UPDATE`. This makes actions on one key take turns, without holding up the key's creates.
2. Apply the restart rule to the key's idle links, in ranges of 50,000 ids. Each statement then stays within the 10-second socket timeout (`service/src/main/resources/application.yaml:52`).
3. Clear `blocked_at`, write the record and commit.

If this exceeds the limit, everything is undone and the links stay blocked. That is the safe outcome.

### Alternatives

| Alternative | Why not |
|---|---|
| Set `deleted_at` to block | Cannot be told apart from the owner's deletion, so SR-5 and SR-11 fail |
| Copy a key block to each of its links | Blocking becomes slow for large keys, and concurrent creates could be missed |
| Cache blocks in each instance | Saves one cheap lookup, but confirmation would need an answer from every instance (SR-13) |
| Separate tables for current blocks | Avoids altering `links`, but adds two lookups per redirect and more parts |
| Work out idle restarts when reading | Needs the whole block history in the state rule. An unblock is rare enough to do the work itself |
| New column for the restarted idle period | 1.1 would ignore it and treat unblocked links as expired |
| An API key with an operator flag | The decision requires a separate credential |
| Operator credentials in the database | Needs a table and a query per attempt, and an empty list would be ambiguous, as it is for API keys |
| Blocks in configuration | Needs a restart of every instance, and gives no record |

## Risks

- RK-1: A read path ignores blocks, so a blocked link redirects. **Mitigation:** a test with two instances blocks a link, then a key, and checks `GET` and `HEAD` on both straight after each confirmation (SR-13).
- RK-2: The operator API opens to ordinary keys through a path variant or a wrong chain order. **Mitigation:** the controller accepts only an operator principal. A test sends no key, an API key and an invalid key to all six operations and to path variants, for existing and missing targets, and expects identical refusals and unchanged tables (SR-8).
- RK-3: A stolen or misused operator credential blocks many links, or unblocks harmful ones. **Mitigation:** the proxy restricts the operator paths, and every action is recorded and logged under a name. A test checks both, and that a withdrawn credential gets 401 after a restart (SR-9, SR-14).
- RK-4: An operator blocks the wrong link or key. **Mitigation:** the lookup shows the owning key first, and unblocking restores everything. A test blocks and unblocks a key and compares its links before and after, except for the idle deadline (SR-5, SR-17).
- RK-5: An operator key leaks through logs, errors, the database or a startup failure. **Mitigation:** extend the existing leak tests to operator keys, including invalid ones and one that equals an API key, both configured and only in the database (SR-9).
- RK-6: The 410 reveals a block. **Mitigation:** a test compares status, headers and body for blocked, expired and deleted links, apart from request-specific values (SR-10).
- RK-7: A browser or proxy keeps a 410 after the link is unblocked. HTTP allows caching a 410, and until now a 410 was almost always permanent. Spring Security should add `no-store` by default, but no code sets it for the 410. **Mitigation:** a test checks the header on the 410 (SR-5).
- RK-8: Overlapping blocks expire a link through blocked time, or revive one that had idled out. **Mitigation:** tests cover both orders of adding and removing two blocks, with the deadline before, between and after them, and a repeated unblock (SR-5 to SR-7).
- RK-9: Unblocking a key with very many idle links exceeds its limit. **Mitigation:** a load test unblocks a key with one million idle links and reports the time. A second test forces a timeout and checks that the links stay blocked and no record exists (SR-5, SR-13).
- RK-10: A long unblock holds the key's row, so another action on that key times out, and an instance that starts meanwhile can fail to provision keys. **Mitigation:** the runbook says not to restart during an unblock. A test checks that a concurrent block gets 503 rather than a false confirmation, that creates by the key still work, and that startup succeeds afterwards (SR-13).
- RK-11: The database is overloaded, perhaps by traffic to the harmful link, and the block fails. **Mitigation:** a failed action answers 503 and never confirms, and it can be repeated safely. A test exhausts the pool, sees 503, then succeeds (SR-13).
- RK-12: The block is stored without its record, or the reverse. **Mitigation:** both are in one transaction. A test makes the record insert fail and checks that the link still redirects (SR-14).
- RK-13: A reason with a null character causes a 500, because PostgreSQL cannot store it, or characters are counted differently than in the database. **Mitigation:** tests for blank, 500, 501, emoji and null-character reasons (SR-15).
- RK-14: The extra lookup slows redirects or changes the duplicate query's plan. **Mitigation:** run the redirect load test before and after, with several thousand API keys, and keep the existing query-plan test (`service/src/test/java/com/example/shortener/links/FragmentDuplicateTest.java:76`).
- RK-15: V7 waits behind a long query and holds up redirects. **Mitigation:** the 2-second lock timeout. A test holds a lock, sees startup fail with nothing changed, releases it and starts again (SR-18).
- RK-16: 1.1 does not work on the upgraded database. **Mitigation:** start the released 1.1 build beside 1.2 and after a rollback, and run its main journey. Run 1.1's statements in an automated test (SR-22).
- RK-17: A repeated or scripted action fills `block_records`, and lookups get slow. Only operators can add records. **Mitigation:** a test looks up a link with 10,000 records within the query timeout (SR-17).

## Accepted gaps

**Blocks that do not hold**

- **1.1 ignores blocks during a deployment.** An operator blocks a link on 1.2 and gets a confirmation. A visitor reaches a 1.1 instance and gets 302. This ends when the last 1.1 instance stops (SR-22).
- **Requests in progress can still redirect.** An instance reads an active link, the block is confirmed, then the instance sends its 302.
- **The same destination can come back.** An operator blocks a link. The same key shortens the URL with an alias or a small change to it, or another key shortens it. The new link redirects. Blocking the key covers only the first case (SR-21).
- **A restored backup or a lossy failover forgets blocks.** An operator blocks a link at 10:00. The database is restored to 09:00, and the link redirects again. Operators must repeat blocks from the `link.block` and `key.block` log lines before they let traffic in.
- **Two links for one URL can exist.** An idle link is blocked, its deadline passes, and a 1.1 instance creates a second link for the URL, which redirects. A create that runs while a block commits, just as the link idles out, has the same result. The operator must block the second link too. If the newer of two such links is the blocked one, a create returns the older, active link.

**Operators**

- **A failed action may have worked.** The commit succeeds but the reply from the database is lost, so the operator gets 503 although the block is in force and recorded. A lookup shows this, and repeating the action is harmless.
- **A withdrawn operator credential works until every instance has restarted.** The operator restarts instance A without it, and the credential still works on instance B.

**Idle links**

- **The new idle period starts slightly early.** An unblock starts at 12:00:00 and commits at 12:00:40 for a very large key. The period counts from 12:00:00. The loss is at most the unblock limit.
- **`idleExpiresAt` can be in the past while a link is blocked.** A link with a deadline on 1 March is blocked on 1 February. On 2 March its owner sees `blocked` with a deadline of 1 March. The contract explains that the period restarts when the block is removed.
- **A changed grace period can change the outcome.** A link is blocked within its 10-minute grace period. The grace period is lowered to 1 minute, then the link is unblocked. It counts as expired when it was blocked, so it stays expired. Raising the setting has the opposite effect.

**After a rollback to 1.1**

- **Stopped links look expired to their owners.** The rollback procedure changes their `expiresAt`, so owners see `expired` and a date in the past until 1.2 returns.
- **An owner can shorten a stopped URL again.** 1.1 sees an expired link and creates a new one, which redirects.

## Rollback

Deploy 1.1 and **leave the schema as it is**. There are no down migrations, and V7 adds only objects that 1.1 does not use. This depends on RK-16, which must be tested before the release. Back up before upgrading.

**1.1 ignores blocks, so every blocked link would work again.** To keep them stopped:

1. Before starting the first 1.1 instance, run the statement below from a database prompt. It saves each blocked link's expiry and then expires the link. 1.1 answers 410 for it.

   ```sql
   BEGIN;
   CREATE TABLE IF NOT EXISTS stopped_links (link_id bigint PRIMARY KEY, expires_at timestamptz);
   INSERT INTO stopped_links
     SELECT l.id, l.expires_at FROM links l JOIN api_keys k ON k.id = l.api_key_id
     WHERE l.blocked_at IS NOT NULL OR k.blocked_at IS NOT NULL
   ON CONFLICT DO NOTHING;
   UPDATE links l SET expires_at = '2000-01-01T00:00:00Z' FROM stopped_links s WHERE s.link_id = l.id;
   COMMIT;
   ```

2. Remove blocked keys from `SHORTENER_API_KEYS`, so that they cannot create new links. At least one other key must remain, because an empty list changes nothing. If a blocked key must keep working, run the statement again regularly.
3. Replace all instances, then follow a blocked link and expect 410.

This uses `expires_at` and not `deleted_at`, so that a deletion by the owner in the meantime is kept.

**Upgrading again.** Once every instance runs 1.2, restore the expiry. The blocks are still stored and apply at once:

```sql
BEGIN;
UPDATE links l SET expires_at = s.expires_at FROM stopped_links s WHERE s.link_id = l.id;
DROP TABLE stopped_links;
COMMIT;
```

Then list the removed keys again if they should authenticate.

| Situation | What to do |
|---|---|
| V7 fails | Nothing to undo. It is rolled back, the new instance exits and 1.1 keeps running |
| Nothing was ever blocked | Skip the statements |
| Records | They stay in `block_records`. 1.1 neither reads nor changes them |
| Idle periods restarted by an unblock | They stay in force on 1.1 |

## Task breakdown

### Contract

- T-1: Add the six operator operations, the operator security scheme, `key-not-found` and the `blocked` status to the contract. Describe blocked links in the duplicate rule, `idleExpiresAt` and the 410. Covers SR-1, SR-2, SR-5, SR-8, SR-11, SR-12, SR-15 to SR-17, SR-23. No dependencies.

### Threat model

- T-2: Add threats for operator credentials, misuse of blocking, bypassing a block and disclosure through the 410, with numbered mitigations. Update R-1. Covers SR-8 to SR-10, SR-14, RK-2 to RK-6; depends on T-1.

### Implementation

- T-3: Capture a populated 1.1.0 database for upgrade tests, and record 1.1's redirect load-test figures. Covers SR-18, RK-14. No dependencies.
- T-4: Add migration V7 and the lock-timeout test. Covers SR-14, SR-18, RK-15; depends on T-3.
- T-5: Add `BLOCKED` and the second expression to `LinkState`, and use them in the duplicate check. Extend `LinkStateTest`. Covers SR-2 to SR-4, SR-6, SR-10 to SR-12, RK-6, RK-7; depends on T-4.
- T-6: Add the operator settings and key parsing, including the check against API keys. Update `TestProperties` and `compose.yaml`. Covers SR-9, SR-19, RK-5; depends on T-2.
- T-7: Add the operator security chain and filter. Covers SR-8, SR-19, RK-2; depends on T-6.
- T-8: Add blocking of links and keys with records and log lines. Covers SR-1, SR-2, SR-4, SR-13, SR-14, RK-11, RK-12; depends on T-5.
- T-9: Add unblocking with the restart rule. Covers SR-5 to SR-7, RK-8 to RK-10; depends on T-8.
- T-10: Add the operator controller, reason validation and lookups. Covers SR-15 to SR-17, RK-13, RK-17; depends on T-7, T-9.
- T-11: Update the annotations, the contract's test copy and `OpenApiExportTest`, including the `status` values. Set the version to 1.2.0. Covers SR-11, SR-23; depends on T-1, T-10.

### Verification

- T-12: Test two 1.2 instances: a link block, a key block, creates during a block, and unblocking. Covers SR-3, SR-13, RK-1; depends on T-10.
- T-13: Test the upgrade of the 1.1 database, and run 1.1's statements against the upgraded schema in the orders listed under Compatibility. Covers SR-18, RK-16; depends on T-10.
- T-14: Run the released 1.1 build beside 1.2, then roll back and upgrade again with the documented statements. Record it as a manual check if `mvn verify` cannot include the build, but test the statements automatically. Covers SR-22, RK-16; depends on T-13.
- T-15: Run the load tests, including unblocking a key with one million idle links, and report the figures beside those from T-3. Covers RK-9, RK-14; depends on T-10.
- T-16: Extend `TraceabilityTest` to the SR and RK ids and the new mitigations, and run `mvn verify`. Depends on T-11 to T-15.

### Docs

- T-17: Write the runbook procedure for a report and for undoing a block, and try it on `docker compose up` with only an operator key. State that a block does not cover a site. Covers SR-20, SR-21; depends on T-11.
- T-18: Add upgrading to 1.2, rolling back to 1.1, repeating blocks after a restore, the operator settings and the proxy rule to the operations guide. Covers SR-9, SR-19, SR-22; depends on T-14, T-15.
- T-19: Update both READMEs, the changelog and the architecture document, including the differences listed above. Covers SR-23; depends on T-16.