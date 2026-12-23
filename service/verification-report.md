# Verification report: URL shortener 1.2

**Result: `mvn -q -B verify` passes with 539 tests, but the load tests missed targets in all three runs.** During the unblock of a
key with one million idle links, some redirects of *other* keys' links got 503 instead of 302 in runs 1 and 2, because no database connection
was free within 1 second. The likely cause is the volume of database writes on a machine that was already busy; this is not proven.
Statistics missed their 1-second p95 in runs 2 and 3 (1,077 and 1,075 ms), and 1.1 missed it once too (1,125 ms). That unblock
also took 88 to 121 s where it finished, longer than the default limit of 60 s, so with default settings it would get 503 and the key would stay blocked.
All other load targets were met in every run. The decision's measure of success is met.

Only files under `src/test/` and this report changed. Verified on 2026-12-23. I found no functional defect in the service.
The two points under "For the service owner" needed a decision before release. It is recorded under
"Service owner's decision on the load tests", after further load tests.

## For the service owner

1. **Unblock very large keys at a quiet time.** It can cause 503s for unrelated visitors. Smaller batches with pauses or a database with
   faster storage may avoid that; neither was tried.
2. **The README's 59 seconds for one million idle links is too optimistic.** Four completed unblocks took 88, 94, 94 and 121 s on this
   laptop. Raise `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` before unblocking a key that large. Going past the limit is safe: M-99 is tested.

## What was tested

As received, the suite passed with 526 tests and named every SR, RK and M id, and `TraceabilityTest` already covered the new ids. 13 tests were added
and two were extended:

| Test | What was not covered before |
|---|---|
| `BlockEvasionTest` (7, new) | Visitors: 14 path variants with 7 methods, and 7 headers. Owners: other spellings of a blocked URL, delete and repeat. Operators: near-miss codes, a secret sent as a key name, keys named `..`, several credentials at once |
| `BlockRaceTest` (5, new) | Both blocks removed at once; 20 simultaneous actions on one target; creates, deletes and stored visits during an action |
| `Released11UpgradeTest.requestsOf11AroundKeyBlock` (new) | 1.1's visits, deletes and duplicate checks before, during and after a key block |
| `TwoInstanceBlockTest` (extended) | Visitors that keep following a link on both instances while it is blocked and unblocked |
| `BlockLoadTest` (extended) | Redirects during the whole unblock, not only its first 10 s. This is what revealed the 503s. It now also prints the first 2 s |

**Upgrade.** `Released11UpgradeTest` restores a database that 1.1.0 filled (11 links, 5 clicks, 3 keys) and starts 1.2 on it.
Nothing is blocked and no link, key or click changes.

**1.1 and 1.2 side by side.** The packaged jars of both versions ran on one database, 1.1 built from the baseline. This was a script outside
the build, because `mvn verify` cannot include the released build. All 38 checks passed:

- 1.1 kept serving while 1.2 upgraded the database, and restarted on it afterwards.
- Link and key blocks were in force on 1.2 at once. 1.1 ignored them, as documented, and never confirmed an operator request (401 or 404).
- Creates, duplicates, aliases, deletes, visits and idempotent retries gave the expected result across both versions, before, during and after a block.
- The rollback statements stopped blocked links on 1.1. After upgrading again, blocks still held, and unblocking restored the links.
- The accepted gap exists: once a blocked link's idle deadline has passed, a create on 1.1 makes a second link, which redirects.

**Known ways round a link block,** confirmed and accepted in the threat model (R-16): the owner can delete the link and create it again, or use an alias. A key block stops both.

**Can the tests fail?** Eight defects were put into temporary copies, one at a time, and six test classes were run. All were caught.

| Seeded defect | Caught by |
|---|---|
| The state rule ignores key blocks | 14 tests |
| Unblocking restarts no idle period | 8 tests |
| The duplicate check does not match blocked links | 5 tests |
| An action takes no lock on its target | Only `BlockRace.recordsMatchTheState` (new) |
| Unblocking revives a link that had idled out | `Block.blockedAtStopTime`, `Block.overlappingBlocks` |
| The key block is ignored when deciding what had idled out | 4 tests |
| The reason is logged | `Block.records` |
| An operator key may equal an API key | `OperatorStartup.rejectsSharedKey` |

## `mvn -q -B verify`

| Run | Tests | Failures | Errors | Skipped | Exit | Time |
|---|---|---|---|---|---|---|
| As received | 526 | 0 | 0 | 0 | 0 | 145 s |
| With the new tests | 539 | 1 | 0 | 0 | 1 | 175 s |
| Final | 539 | 0 | 0 | 0 | 0 | 149 s |

The failure was in a new test's comment: it named the threat model's `R-16`, which `TraceabilityTest` took for an unknown 1.1 risk. Rewording it was the
only change before the final run. No test is disabled or uses assumptions. Load tests are not in these figures.

## Load tests

`mvn -B test -Pload` was run three times on 1.2 and three times on 1.1, alternating, with no other command running.

**The machine was not quiet:** MacBook Pro 16,1 (Core i7-9750H, 6 cores, 16 GB), macOS 26.7.4, Temurin 25.0.5.1, PostgreSQL 17 in Docker
Desktop 29.10.2. Browser and video processes were using the CPU, and client, service and database shared it. In later control
measurements the load average reached 37 on 12 threads. Treat the figures as indicative.

### 1.2

Latencies are p95 / p99 in milliseconds, or p95 alone where the target has no p99.

| Measurement | Target | Run 1 | Run 2 | Run 3 | Met |
|---|---|---|---|---|---|
| Redirects of idle links, 500/s | 50 / 100 | 7.7 / 31.3 | 5.2 / 14.7 | 16.9 / 97.5 | Yes |
| Redirects of other links, 500/s | 50 / 100 | 3.4 / 7.6 | 3.4 / 7.4 | 3.6 / 10.3 | Yes |
| Redirects over 5,000 keys, 500/s | 50 / 100 | 4.8 / 55.9 | 3.5 / 8.6 | 5.2 / 33.2 | Yes |
| Redirects during a large unblock, 500/s | 50 / 100, all 302 | **503s in the second 10 s**; first 10 s 3.7 / 6.2 | **503s in the third 10 s**; before that at worst 4.9 / 28.8 | at worst 40.4 / 80.9 | **No: runs 1 and 2** |
| Creates and details, 50/s | 200 | 19.4 | 24.3 | 20.2 | Yes |
| Statistics over one million clicks | 1,000 | 742 | **1,077** | **1,075** | **No: runs 2 and 3** |
| Clicks and visits stored | 5 s | Yes | Yes | Yes | Yes |
| Block of a key with one million links | none | 51 ms | 22 ms | 36 ms | |
| Unblock of that key | none; default limit 60 s | not known, test ended | not known, test ended | 94 s | |
| Upgrade of a large 1.0 database | succeeds | 4.7 s | 3.6 s | 5.2 s | Yes |

### 1.1, measured the same way

| Measurement | Target | Run 1 | Run 2 | Run 3 | Met |
|---|---|---|---|---|---|
| Redirects of idle links | 50 / 100 | 6.2 / 21.4 | 4.7 / 10.6 | 6.3 / 31.0 | Yes |
| Redirects of other links | 50 / 100 | 3.7 / 9.6 | 8.6 / 34.6 | 3.9 / 18.0 | Yes |
| Redirects over 5,000 keys | 50 / 100 | 3.2 / 8.7 | 3.4 / 37.3 | 3.3 / 22.3 | Yes |
| Creates and details | 200 | 19.0 | 22.0 | 17.0 | Yes |
| Statistics over one million clicks | 1,000 | 710 | 826 | **1,125** | **No: run 3** |
| Upgrade of a large 1.0 database | succeeds | 4.1 s | 5.0 s | 5.2 s | Yes |

**The block lookup shows no consistent slowdown** in medians (1.5 to 2.2 ms on both). 1.2's p95 and p99 were higher in some runs and lower in others.

### The first two seconds after a start

Each packaged jar was started afresh on the same database (1.2 million links, 5,001 keys), and got 500 redirects per second as soon as it was ready.
The load generator had been warmed up before. All answers were 302.

| Version and window | Target | Run 1 | Run 2 | Run 3 | Met |
|---|---|---|---|---|---|
| 1.1, first 2 s | 50 / 100 | 36.6 / 60.2 | **153.4 / 222.9** | 43.6 / 94.3 | **No: run 2** |
| 1.2, first 2 s | 50 / 100 | 21.6 / 37.2 | 42.3 / 71.1 | 32.7 / 63.9 | Yes |
| 1.1, next 8 s | 50 / 100 | 12.2 / 30.2 | 12.0 / 24.6 | 9.9 / 40.0 | Yes |
| 1.2, next 8 s | 50 / 100 | 15.9 / 30.6 | 27.9 / 58.7 | 14.2 / 36.6 | Yes |

1.2 does not start slower than 1.1. The Maven load tests discard their own first 2 seconds. In `BlockLoadTest` those were 134.9 / 188.6, 6.3 / 22.4 and
231.0 / 311.5 on 1.2. The 1.1 copy of that test reused a warm service, so its figures (about 4 / 10) are not comparable.

### Why the targets were missed

**503s during a large unblock.** The log shows `CannotGetJdbcConnectionException`: all 20 connections were busy for over a second. These controls were run afterwards:

| Control | Result |
|---|---|
| 1.2, the same unblock, three more times | No 503. It took 121, 88 and 94 s. In 11, 5 and 3 single seconds p99 was above 100 ms, at worst 489 ms |
| 1.2, 10 s before the first of these unblocks, with nothing being unblocked | 905 of 5,000 redirects got 503, and p95 was 8.7 s |
| 1.2 and 1.1 without an unblock, three times each, alternating | No 503, and all within the targets |
| 1.1, while the same million rows were updated with SQL | No 503, p99 40 ms overall, but one redirect took 590 ms |

- Redirects also stalled without an unblock, and 1.1 slowed down under the same writes. That points to the database and the busy machine rather than the new lookup.
- The severe stall without an unblock happened only on 1.2, once, and was not explained. Repeat these runs on a quiet machine before relying on this conclusion.

**Statistics.** The median stayed at 656 to 680 ms. With 20 requests, the test's p95 is the slowest one, so a single slow request misses the target. 1.1 missed it as well, and
the statistics code did not change in 1.2.

## Follow-up load tests

Run after this report was first accepted, on the same code, service and laptop, with fewer other programs active. They were not
run by the verification stage. **They do not show that every target is met: two of three rounds missed a redirect target.**

`mvn -B test -Pload`, p95 / p99 in milliseconds:

| Measurement | Target | Round 1 | Round 2 | Round 3 |
|---|---|---|---|---|
| Redirects of idle links, 500/s | 50 / 100 | 3.7 / 6.1 | 3.0 / 5.1 | 5.8 / **437.9** |
| Redirects of other links, 500/s | 50 / 100 | 2.0 / 2.9 | 1.9 / 2.9 | 2.5 / 3.5 |
| Redirects over 5,000 keys, 500/s | 50 / 100 | 1.9 / 2.3 | **111.4 / 200.1** | 2.3 / 29.3 |
| Redirects during a large unblock, 500/s | 50 / 100, all 302 | at worst 3.3 / 19.4 | not reached | at worst 30.2 / 93.8 |
| Creates and details, 50/s | 200 | 14.9 | 15.2 | 17.4 |
| Statistics over one million clicks | 1,000 | 800 | 665 | 845 |
| Unblock of a key with one million idle links | none; default limit 60 s | 72 s | not reached | 96 s |

- **No 503 occurred** in any round, and statistics met their target in all three.
- Both misses happened while nothing was being unblocked. Round 2 overlapped with the start of the release check on the same laptop.

**1.1 and 1.2 compared.** Both packaged jars ran at once on one database (1.2 million links, 5,001 keys) and took turns at 500
redirects per second for 8 seconds. All 14 runs met the targets, and every answer was 302.

| Database | Version | Runs | p50 | p95 | p99 |
|---|---|---|---|---|---|
| Settled | 1.1 | 3 | 1.9 to 2.6 | 5.2 to 8.5 | 25.8 to 36.8 |
| Settled | 1.2 | 3 | 2.0 to 2.7 | 6.0 to 13.8 | 31.0 to 38.1 |
| Just after rewriting 300,000 links | 1.1 | 4 | 1.9 to 2.1 | 4.0 to 8.4 | 24.7 to 42.5 |
| Just after rewriting 300,000 links | 1.2 | 4 | 2.0 to 2.3 | 3.7 to 15.3 | 6.4 to 55.6 |

The two versions overlap, so these runs show no slowdown in 1.2. The occasional stalls are most likely the laptop's, which runs the
client, service and database together, but that is not proven, and neither is the cause of the earlier 503s.

## Service owner's decision on the load tests

The service owner accepts the missed load targets for releasing 1.2, because of the hardware limits of the load-test
environment. The missed runs above stay on record. The targets themselves are unchanged and remain unproven on production-like
hardware, so the load tests must be repeated there before a public deployment.

The owner also accepts, for this release, the residual risks R-1 to R-20 in `threat-model.md`. This includes the ways round a link block
in R-16: the owner of a blocked link can delete it, or wait for its `expiresAt`, and shorten the URL again. The answer to that is a
key block.

## Docker Compose

Built and started with `docker compose up --build`. It was ready after 44 s including the build, with V1 to V7 applied.

| README example | Result |
|---|---|
| Create a link; with alias, expiry and `Idempotency-Key`; with `idleExpiryDays` | 201 each. The first code is `1000` |
| Follow `spring-sale`, details, both statistics requests | 302, 200, 200, 200. No click was counted yet, because the request came at once |
| Delete, then follow | 204, then 410 |
| Look up `1000` as an operator | 200: key `dev`, `active`, no records |
| Block the link, follow | 200, then 410 |
| Unblock it, follow | 200, then 302 to the original URL |
| Block the key, follow | 200, then 410 |
| Unblock the key | 200 |

The only warnings in the service's log were springdoc's notice that `/v3/api-docs` is enabled. `docker compose down -v` then removed the containers, network and volume, and port 8080 was free.

## Success measure

**Met.** It was checked on Docker Compose with a second 1.2 instance on port 8081 and the same database, using only an operator key:

| Measure from the decision | Evidence |
|---|---|
| Once a block is confirmed, no instance redirects the link | A link blocked through 8080, and a key blocked through 8081, gave 410 on both for `GET` and `HEAD` straight away. So did a link created during the key block. It still held after one instance restarted. `TwoInstanceBlockTest` checks the same under continuous requests |
| An operator can block without touching the database | Every action used the operator API. An API key got 401 |
| Unblocking restores the link | After the key was unblocked, its links redirected on both instances, except the one with its own block. That one redirected to its original URL once its block was removed. `BlockTest.overlappingBlocks` covers idle links blocked for longer than their idle period |

This holds once every instance runs 1.2. It does not hold for 1.1 instances (SR-22).

## Limits

- **SR-20 to SR-22:** the operations guide is outside this folder, so its runbook was not checked. Tests cover the README's text and examples and the rollback statements from the impact analysis.
- **RK-14 and part of RK-9** are tested only with `-Pload`.
- **M-79:** shown by refusing requests while no connection is free, not by counting queries.
- **Clocks** that differ between instances were not tested, except for a visit stored slightly ahead.

## Traceability

Entries are `Class.method`, without the `Test` suffix of the class. `TraceabilityTest` fails the build if an id is no longer named.
M-1 to M-66 are unchanged and listed in `test-report.md`, except that M-29 now leaves out the operator operations, which M-74 and M-75 cover. M-67 to M-73 describe 1.1 behaviour that the threat model numbers since 1.2.

### Change requirements

| Id | Tests |
|---|---|
| SR-1 | `Block.looksLikeAnyGoneLink`, `Block.ownerKeepsAccess` |
| SR-2 | `BlockEvasion.deleteAndRepeat`, `BlockEvasion.secretInsteadOfName`, `BlockEvasion.unusualNames`, `Block.blocksKey` |
| SR-3 | `BlockEvasion.deleteAndRepeat`, `Block.blocksKey`, `Released11Upgrade.statementsOf11UnderKeyBlock`, `TwoInstanceBlock.inForceEverywhere` |
| SR-4 | `OperatorStartup.restarts`, `Released11Upgrade.statementsOf11UnderKeyBlock` |
| SR-5 | `OperatorStartup.rejectsUnblockTimeout`, `BlockRace.deletesDuringActions`, `Block.restoresLinks`, `Block.overlappingBlocks`, `Block.doesNotReviveLinks`, `OperatorRequest.unblockTimesOut` |
| SR-6 | `BlockRace.removesBothBlocks`, `Block.blocksAreIndependent`, `Released11Upgrade.requestsOf11AroundKeyBlock` |
| SR-7 | `BlockRace.removesBothBlocks`, `BlockRace.visitsDuringUnblock`, `Block.overlappingBlocks`, `Block.blockedAtStopTime`, `Block.repeatedActions`, `Block.waitingVisit`, `Released11Upgrade.keepsLaterVisitOf11`, `Released11Upgrade.requestsOf11AroundKeyBlock` |
| SR-8 | `BlockEvasion.severalCredentials`, `OperatorAccess.refusesOthers`, `OperatorAccess.pathVariants`, `OperatorAccess.operatorIsNoOwner` |
| SR-9 | `OperatorStartup.restarts`, `BlockEvasion.severalCredentials`, `Block.records`, `OperatorAccess.leaksNoKey`, `OperatorKeys.finds` |
| SR-10 | `BlockEvasion.visitorVariants`, `Block.looksLikeAnyGoneLink` |
| SR-11 | `Block.blocksKey`, `Block.ownerKeepsAccess` |
| SR-12 | `BlockEvasion.repeatedCreates`, `BlockEvasion.deleteAndRepeat`, `BlockRace.createsDuringBlock`, `Block.duplicateOfBlockedLink`, `Block.noDuplicateOfInactiveBlockedLink` |
| SR-13 | `BlockLoad.redirectsAndLargeUnblock`, `BlockRace.recordsMatchTheState`, `OperatorRequest.lockedTargets`, `OperatorRequest.exhaustedPool`, `TwoInstanceBlock.inForceEverywhere` |
| SR-14 | `BlockRace.recordsMatchTheState`, `Block.repeatedActions`, `Block.records`, `OperatorRequest.sqlInReason`, `OperatorRequest.recordAndStateBelongTogether` |
| SR-15 | `OperatorRequest.rejectsReason`, `OperatorRequest.acceptsLongestReason`, `OperatorRequest.rejectsUnreadableBody` |
| SR-16 | `BlockEvasion.nearMisses`, `BlockEvasion.secretInsteadOfName`, `BlockEvasion.unusualNames`, `OperatorRequest.rejectsMissingTarget`, `OperatorRequest.unknownTargets` |
| SR-17 | `Block.blocksAreIndependent`, `OperatorRequest.lookups`, `OperatorRequest.manyRecords` |
| SR-18 | `OperatorStartup.migrationDoesNotQueue`, `Released11Upgrade.keepsReleasedData`, `Released11Upgrade.statementsOf11DuringBlock` |
| SR-19 | `OperatorStartup.withoutOperators`, `OperatorKeys.emptyList` |
| SR-20 | `OperatorStartup.readmeExamplesWork` |
| SR-21 | `OperatorStartup.readmeExamplesWork`, `Block.coversOneLink` |
| SR-22 | `OperatorStartup.readmeExamplesWork`, `Released11Upgrade.rollbackStatements`, `Released11Upgrade.releasedMigrationsAcceptUpgrade` |
| SR-23 | `OpenApiExport.exportsAndMatchesContract`, `OperatorStartup.readmeExamplesWork` |

### Risks

| Id | Tests |
|---|---|
| RK-1 | `BlockEvasion.visitorVariants`, `TwoInstanceBlock.inForceEverywhere` |
| RK-2 | `OperatorAccess.refusesOthers`, `OperatorAccess.pathVariants` |
| RK-3 | `OperatorStartup.restarts`, `Block.records` |
| RK-4 | `BlockEvasion.nearMisses`, `Block.restoresLinks` |
| RK-5 | `OperatorStartup.rejectsSharedKey`, `BlockEvasion.secretInsteadOfName`, `OperatorAccess.leaksNoKey`, `OperatorKeys.hidesKeys` |
| RK-6 | `Block.looksLikeAnyGoneLink` |
| RK-7 | `Block.looksLikeAnyGoneLink` |
| RK-8 | `BlockRace.removesBothBlocks`, `Block.overlappingBlocks`, `Block.blockedAtStopTime` |
| RK-9 | `BlockLoad.redirectsAndLargeUnblock`, `OperatorRequest.unblockTimesOut` |
| RK-10 | `OperatorStartup.startsAfterLongUnblock`, `OperatorRequest.lockedTargets` |
| RK-11 | `OperatorRequest.exhaustedPool` |
| RK-12 | `BlockRace.recordsMatchTheState`, `OperatorRequest.recordAndStateBelongTogether` |
| RK-13 | `OperatorRequest.rejectsReason`, `OperatorRequest.acceptsLongestReason` |
| RK-14 | `BlockLoad.redirectsAndLargeUnblock`, `ReleasedMitigations.fragmentIndex` |
| RK-15 | `OperatorStartup.migrationDoesNotQueue` |
| RK-16 | `Released11Upgrade.statementsOf11DuringBlock`, `Released11Upgrade.keepsLaterVisitOf11`, `Released11Upgrade.statementsOf11UnderKeyBlock`, `Released11Upgrade.requestsOf11AroundKeyBlock`, `Released11Upgrade.rollbackStatements`, `Released11Upgrade.releasedMigrationsAcceptUpgrade` |
| RK-17 | `OperatorRequest.manyRecords` |

### New mitigations

| Id | Tests |
|---|---|
| M-67 | `ReleasedMitigations.fragments` |
| M-68 | `ReleasedMitigations.fragmentIndex` |
| M-69 | `ReleasedMitigations.idleDays` |
| M-70 | `ReleasedMitigations.otherRequests` |
| M-71 | `ReleasedMitigations.lateVisits` |
| M-72 | `ReleasedMitigations.visitsDuringOutage` |
| M-73 | `ReleasedMitigations.storesOnlyVisitTime` |
| M-74 | `OperatorAccess.refusesOthers` |
| M-75 | `OperatorAccess.pathVariants` |
| M-76 | `OperatorAccess.operatorIsNoOwner` |
| M-77 | `OperatorStartup.rejectsSharedKey` |
| M-78 | `OperatorStartup.withoutOperators` |
| M-79 | `OperatorRequest.exhaustedPool` |
| M-80 | `OperatorAccess.leaksNoKey` |
| M-81 | `OperatorAccess.leaksNoKey` |
| M-82 | `OperatorStartup.rejectsSharedKey`, `OperatorStartup.rejectsWeakKeys`, `OperatorKeys.rejects` |
| M-83 | `OperatorStartup.restarts` |
| M-84 | `OperatorStartup.packagesNoDevelopmentKey` |
| M-85 | `OperatorRequest.rejectsReason` |
| M-86 | `BlockEvasion.nearMisses`, `OperatorRequest.unknownTargets` |
| M-87 | `BlockRace.visitsDuringUnblock`, `Block.restoresLinks` |
| M-88 | `BlockRace.deletesDuringActions`, `Block.overlappingBlocks`, `Block.doesNotReviveLinks` |
| M-89 | `Block.repeatedActions` |
| M-90 | `Block.blocksAreIndependent` |
| M-91 | `BlockEvasion.repeatedCreates`, `BlockRace.createsDuringBlock`, `Block.duplicateOfBlockedLink` |
| M-92 | `BlockEvasion.deleteAndRepeat`, `Block.blocksKey` |
| M-93 | `OperatorStartup.restarts` |
| M-94 | `Block.blocksAreIndependent` |
| M-95 | `BlockRace.deletesDuringActions`, `Block.deletedBlockedLink` |
| M-96 | `BlockEvasion.visitorVariants`, `TwoInstanceBlock.inForceEverywhere` |
| M-97 | `OperatorRequest.lockedTargets`, `OperatorRequest.exhaustedPool` |
| M-98 | `BlockRace.recordsMatchTheState`, `OperatorRequest.recordAndStateBelongTogether` |
| M-99 | `BlockLoad.redirectsAndLargeUnblock`, `OperatorRequest.unblockTimesOut` |
| M-100 | `Block.looksLikeAnyGoneLink` |
| M-101 | `Block.looksLikeAnyGoneLink` |
| M-102 | `Block.blocksKey` |
| M-103 | `Block.hidesOtherKeysBlockedLink` |
| M-104 | `Block.records` |
| M-105 | `BlockRace.recordsMatchTheState`, `Block.records` |
| M-106 | `OperatorStartup.restarts` |
| M-107 | `OperatorRequest.unknownTargets`, `OperatorRequest.sqlInReason` |
| M-108 | `OperatorRequest.manyRecords` |
