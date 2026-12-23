# Verification report: URL shortener 1.1

**Result: passed. `mvn -q -B verify` succeeds with 438 tests, none failed or skipped. Every load target is met. The
service works under Docker Compose, and stopping it right after some clicks lost none. No defect was found in the service.**

Only files under `src/test/` and this report changed. Verified on 2026-12-23.

## What was tested

- **As received:** the suite already named every CR and R, and passed with 434 tests. It was then checked against the
  change request and the impact analysis for behaviour that no test covered.
- **Added:** four tests that close the gaps found.

| New test | What was not covered before |
|---|---|
| `UpgradeAndOperations.crashLosesOnlyUnstoredVisits` | A real crash (CR-32). It kills a separate process while a visit cannot be stored. Earlier tests only closed the service normally |
| `UpgradeAndOperations.configuresGracePeriod` | That a configured grace period takes effect, also on existing links, and that the default expiry limits idle links (CR-17 to CR-19). Earlier tests only covered invalid values |
| `ReleasedDatabaseUpgrade.rejectsDifferentBodyForReleasedKey` | A 1.0 idempotency key sent with another URL after the upgrade is still a 422 (CR-12, R-10) |
| `ReleasedDatabaseUpgrade.countsReleasedClicks` | Statistics over clicks that 1.0 recorded (CR-5) |

**Upgrade test.** `ReleasedDatabaseUpgradeTest` restores a dump of a database that version 1.0.0 filled through its API: 9 links
(with fragments, an alias, expired, deleted, and of two keys), 5 clicks and an idempotency record. It starts 1.1 on it and
checks the data, redirects, duplicates, retries and statistics.

## `mvn -q -B verify`

| Run | Tests | Failures | Errors | Skipped | Exit | Time |
|---|---|---|---|---|---|---|
| As received | 434 | 0 | 0 | 0 | 0 | 88 s |
| Final, with the new tests | 438 | 0 | 0 | 0 | 0 | 99 s |

The load tests are not in these figures. No test is disabled or uses assumptions, which `TraceabilityTest` also checks.

## Load tests

Run with `mvn -q -B test -Pload`. All passed, and **no target was missed**.

**Machine:** MacBook Pro 16,1, Intel Core i7-9750H at 2.60 GHz (6 cores, 12 threads), 16 GB memory, macOS 26.7.4, Temurin
25.0.5.1. PostgreSQL 17 ran in Docker Desktop 29.10.2 (12 CPUs, 7.9 GB). Client, service and database shared this machine and other
applications were open, so the figures are indicative, not a capacity statement.

**Data:** one million links and one million clicks. Each figure follows a warm-up of 2 seconds.

| Requirement | Load | Target | Measured on 1.1 | Met |
|---|---|---|---|---|
| CR-35, NFR-20: redirects of idle links | 500/s for 15 s | p95 50 ms, p99 100 ms | p95 3.2 ms, p99 4.2 ms | Yes |
| NFR-20: redirects of other links | 500/s for 15 s | p95 50 ms, p99 100 ms | p95 2.5 ms, p99 3.3 ms | Yes |
| NFR-21: creates and details | 50/s for 10 s | p95 200 ms | p95 17.3 ms | Yes |
| NFR-22: statistics over one million clicks | 1/s for 20 s | p95 1 s | p95 700.5 ms | Yes |
| CR-33, NFR-23: visits and clicks stored | after the redirects | 5 s | Within 5 s; no visit rejected | Yes |
| CR-38: upgrade with default settings | 1M links, 1M clicks, 100,000 idempotency records | Succeeds | Started in 4.3 s; V5 3.3 s, V6 0.01 s | Yes |

**Redirects before and after idle expiry (CR-47).** The three builds ran one after another on the same machine, once each.

| Build | Links followed | p95 | p99 |
|---|---|---|---|
| Released 1.0.0 | Ordinary | 3.2 ms | 4.2 ms |
| After the refactor, before idle expiry (commit `642df89`) | Ordinary | 3.3 ms | 5.6 ms |
| 1.1 | Ordinary | 2.5 ms | 3.3 ms |
| 1.1 | Idle, so each redirect is a visit | 3.2 ms | 4.2 ms |

Idle expiry shows no measurable slowdown. Differences of about a millisecond between single runs are noise.

**Warm-up, not counted by the tests:** the first 2 seconds after a start are slower. For creates and details, p95 was 310 ms on
1.1, 342 ms after the refactor and 232 ms on 1.0. For redirects of idle links it was 26 ms, with p99 72 ms.

## Docker Compose

Built and started with `docker compose up --build`. No other step was needed, and V1 to V6 were applied.

| README example | Result |
|---|---|
| Create a link | 201, code `1000` |
| Create with an alias, expiry and `Idempotency-Key` | 201 |
| Create with `idleExpiryDays: 30` | 201, with `idleExpiresAt` 30 days after creation |
| Follow `spring-sale` | 302 to the long URL |
| Details | 200, `active` |
| Statistics, last 30 days | 200. 0 clicks at once and 1 when asked again later, as the README's "about 1 s later" says |
| Statistics for a period | 200 |
| Delete, then follow | 204, then 410 |

Also seen: `/a%2Fb` gets 400, `/a.b` gets 404, and `idleExpiryDays: 0` gets a 400 that names the field.

**Stopping right after clicks.** 40 redirects of `1000` and then 10 of the idle link `1001` were followed at once by
`docker compose stop shortener`.

- It stopped in 0.7 s with exit code 143, so by SIGTERM and not killed.
- All 50 clicks were in the database, and `last_visited_at` of `1001` was the time of its last click.
- After a restart, the details of `1001` showed 30 days from that click.

The only warnings in the log were springdoc's notice that `/v3/api-docs` is enabled. Afterwards `docker compose down -v` removed
the containers, network and volume, and port 8080 was free.

## Checks by hand

`mvn verify` cannot include the released build, so these used it from git (commit `be53e02`) in a temporary folder.

- **The bug exists on 1.0 (CR-44):** all 9 cases of `FragmentRegressionTest` fail on 1.0.0, and pass on 1.1.
- **The refactor edited no test (CR-7):** its commit only adds `LinkStateTest`. Its whole suite passes (373 tests).
- **Rolling upgrade and rollback (CR-39, CR-40, R-13):** 1.0.0 and 1.1.0 ran against one database, and all 23 checks passed:
  - 1.1 upgraded the database while 1.0 was running.
  - 1.0 then still created, followed, showed, counted and deleted links, by its own rules.
  - Idempotent retries replayed in both directions.
  - Links that 1.0 made after the upgrade followed the fragment rule on 1.1.
  - 1.0 started again on the upgraded database, and later 1.1 did too.
  - As documented, a link that had idled out works again while 1.0 is running.

**Can the tests fail?** Seven defects were put into a temporary copy, one at a time. Four test classes were run, and caught all seven.

| Seeded defect | Caught by |
|---|---|
| An older visit overwrites a newer one | `IdleExpiry.storesOutOfOrder` |
| No margin before the stop time | `IdleExpiry.doesNotRevive` |
| The configured grace period is ignored | `UpgradeAndOperations.configuresGracePeriod` (new) |
| The fragment is not compared | `FragmentRegression` and `ReleasedDatabaseUpgrade`, several tests |
| A 1.1 marker left on a record that 1.0 replaced is trusted | `ReleasedDatabaseUpgrade.replaysAfterReleasedInstanceReusedExpiredKey` |
| The body of an idempotent retry is not compared | `ReleasedDatabaseUpgrade.rejectsDifferentBodyForReleasedKey` (new) |
| Visits are not recorded | Nine tests, among them `UpgradeAndOperations.crashLosesOnlyUnstoredVisits` (new) |

## Limits

- **Only in the load profile:** CR-35, CR-38, CR-47, R-1 and R-11 are tested only with `-Pload`, so an ordinary build does not check them.
- **CR-50:** tests cover the metrics that the operations guide relies on. The guide itself is outside this folder.
- **CR-11:** for a record written by 1.0, a retry that changes only `idleExpiryDays` gets the original response, not 422, because
  1.0 did not store the field. The impact analysis accepts this until those records expire.
- **CR-21:** the 5-second margin assumes that the instances' clocks are roughly synchronized. This was not tested with clocks that differ.

## Traceability

Entries are `Class.method`, without the `Test` suffix of the class. `TraceabilityTest` fails the build if an id is no longer named.

### Change requirements

| Id | Tests | Also |
|---|---|---|
| CR-1 | `FragmentDuplicate.longestFragments`, `FragmentDuplicate.usesTheFragmentIndex`, `FragmentRegression.sectionsOfOnePageGetTheirOwnLinks`, `FragmentRegression.anyDifferenceInTheFragmentCounts`, `ReleasedDatabaseUpgrade.createsBesideReleasedLink` |  |
| CR-2 | `FragmentDuplicate.concurrentCreates`, `ReleasedDatabaseUpgrade.findsReleasedLink` |  |
| CR-3 | `FragmentRegression.anyDifferenceInTheFragmentCounts`, `ReleasedDatabaseUpgrade.createsBesideReleasedLink`, `UrlPolicy.returnsFragment` |  |
| CR-4 | `ReleasedDatabaseUpgrade.findsReleasedLink`, `ReleasedDatabaseUpgrade.createsBesideReleasedLink` |  |
| CR-5 | `ReleasedDatabaseUpgrade.keepsExistingData`, `ReleasedDatabaseUpgrade.countsReleasedClicks` |  |
| CR-6 | `IdleExpiry.expires`, `LinkState.beforeExpiry`, `LinkState.fromExpiry`, `LinkState.withoutExpiry`, `LinkState.deleted` |  |
| CR-7 | `LinkState.beforeExpiry`, `LinkState.fromExpiry` | existing tests unedited, see "Checks by hand" |
| CR-8 | `IdleExpiry.creates` |  |
| CR-9 | `IdleExpiry.rejects`, `IdleExpiry.reportsAllFields` |  |
| CR-10 | `IdleExpiry.withoutIdleExpiry`, `ReleasedDatabaseUpgrade.keepsExistingData` |  |
| CR-11 | `IdleExpiry.idempotency` |  |
| CR-12 | `ReleasedDatabaseUpgrade.replaysReleasedResponse`, `ReleasedDatabaseUpgrade.rejectsDifferentBodyForReleasedKey`, `ReleasedDatabaseUpgrade.replaysAfterReleasedInstanceReusedExpiredKey` |  |
| CR-13 | `IdleExpiry.duplicateKeepsSetting` |  |
| CR-14 | `IdleExpiry.creates` |  |
| CR-15 | `IdleExpiry.visitsRestartThePeriod`, `IdleExpiry.otherRequestsAreNotVisits`, `VisitWriter.keepsLatest`, `VisitWriter.keepsVisitsMadeMeanwhile` |  |
| CR-16 | `UpgradeAndOperations.instancesShareVisits`, `IdleExpiry.storesOutOfOrder`, `VisitWriter.keepsLatest` |  |
| CR-17 | `UpgradeAndOperations.configuresGracePeriod`, `IdleExpiry.expires`, `IdleExpiry.visitsRestartThePeriod` |  |
| CR-18 | `Startup.rejectsGracePeriod`, `UpgradeAndOperations.configuresGracePeriod` |  |
| CR-19 | `UpgradeAndOperations.configuresGracePeriod`, `IdleExpiry.fixedExpiryWins` |  |
| CR-20 | `UpgradeAndOperations.idledOutLinkRecordsNothing`, `IdleExpiry.doesNotRevive`, `VisitWriter.dropsRejected` |  |
| CR-21 | `IdleExpiry.doesNotRevive` |  |
| CR-22 | `UpgradeAndOperations.idledOutLinkRecordsNothing`, `IdleExpiry.expires` |  |
| CR-23 | `IdleExpiry.visitsRestartThePeriod` |  |
| CR-24 | `IdleExpiry.creates`, `IdleExpiry.fixedExpiryWins` |  |
| CR-25 | `IdleExpiry.expires` |  |
| CR-26 | `IdleExpiry.creates`, `IdleExpiry.duplicateKeepsSetting` |  |
| CR-27 | `IdleExpiry.withoutIdleExpiry` |  |
| CR-28 | `UpgradeAndOperations.visitsOutliveClicks`, `IdleExpiry.survivesLateWrites`, `IdleExpiry.skipsLockedLinks` |  |
| CR-29 | `UpgradeAndOperations.visitsOutliveClicks`, `IdleExpiry.countsWithoutClick` |  |
| CR-30 | `IdleExpiry.survivesLateWrites`, `IdleExpiry.skipsLockedLinks`, `VisitWriter.retriesWithoutLimit`, `VisitWriter.groupsAreIndependent`, `VisitWriter.threadSurvivesFailure` |  |
| CR-31 | `Startup.storesVisitsOnShutdown`, `UpgradeAndOperations.drainsTogether`, `BackgroundWriter.stopsTogether`, `VisitWriter.drains`, `VisitWriter.givesUpAtLimit` |  |
| CR-32 | `UpgradeAndOperations.instancesShareVisits`, `UpgradeAndOperations.crashLosesOnlyUnstoredVisits` |  |
| CR-33 | `Load.idleRedirects`, `UpgradeAndOperations.instancesShareVisits` |  |
| CR-34 | `UpgradeAndOperations.instancesShareVisits`, `IdleExpiry.storesOutOfOrder` |  |
| CR-35 | `Load.idleRedirects` |  |
| CR-36 | `UpgradeAndOperations.storesNothingAboutVisitors` |  |
| CR-37 | `Startup.migrationDoesNotQueueBehindLongQueries`, `UpgradeAndOperations.upgradesLargeDatabase`, `ReleasedDatabaseUpgrade.keepsExistingData` |  |
| CR-38 | `UpgradeAndOperations.upgradesLargeDatabase` |  |
| CR-39 | `UpgradeAndOperations.releasedMigrationsAcceptUpgrade`, `ReleasedDatabaseUpgrade.replaysAfterReleasedInstanceReusedExpiredKey` | the released build, see "Checks by hand" |
| CR-40 | `ReleasedDatabaseUpgrade.handlesLinksThatReleasedInstancesStillCreate` |  |
| CR-41 | `ErrorsAndOperations.malformedPaths` |  |
| CR-42 | `ErrorsAndOperations.malformedPaths` |  |
| CR-43 | `OpenApiExport.exportsAndMatchesContract` | contract; the README text is checked by `UpgradeAndOperations.readmeExamplesWork` |
| CR-44 | `FragmentRegression.sectionsOfOnePageGetTheirOwnLinks`, `FragmentRegression.anyDifferenceInTheFragmentCounts` | fails on 1.0, see "Checks by hand" |
| CR-45 | `ReleasedDatabaseUpgrade.keepsExistingData`, `ReleasedDatabaseUpgrade.findsReleasedLink`, `ReleasedDatabaseUpgrade.createsBesideReleasedLink`, `ReleasedDatabaseUpgrade.handlesLinksThatReleasedInstancesStillCreate`, `ReleasedDatabaseUpgrade.replaysReleasedResponse`, `ReleasedDatabaseUpgrade.rejectsDifferentBodyForReleasedKey`, `ReleasedDatabaseUpgrade.countsReleasedClicks` |  |
| CR-46 | `Traceability.everyIdIsNamed` |  |
| CR-47 | `Load.idleRedirects` | "Load tests" below |
| CR-48 | `OpenApiExport.exportsAndMatchesContract` |  |
| CR-49 | `UpgradeAndOperations.readmeExamplesWork` | "Docker Compose" below |
| CR-50 | `IdleExpiry.metrics`, `VisitWriter.retriesWithoutLimit` | metrics only; the guide was read, not tested |

### Risks

| Id | Tests | Also |
|---|---|---|
| R-1 | `UpgradeAndOperations.upgradesLargeDatabase` |  |
| R-2 | `FragmentDuplicate.usesTheFragmentIndex` |  |
| R-3 | `LinkState.beforeExpiry`, `LinkState.fromExpiry` |  |
| R-4 | `Startup.migrationDoesNotQueueBehindLongQueries` |  |
| R-5 | `IdleExpiry.doesNotRevive` |  |
| R-6 | `IdleExpiry.survivesLateWrites` |  |
| R-7 | `VisitWriter.keepsLatest` |  |
| R-8 | `UpgradeAndOperations.instancesShareVisits`, `IdleExpiry.storesOutOfOrder` |  |
| R-9 | `UpgradeAndOperations.drainsTogether` |  |
| R-10 | `IdleExpiry.idempotency`, `ReleasedDatabaseUpgrade.replaysReleasedResponse`, `ReleasedDatabaseUpgrade.rejectsDifferentBodyForReleasedKey`, `ReleasedDatabaseUpgrade.replaysAfterReleasedInstanceReusedExpiredKey` |  |
| R-11 | `Load.idleRedirects` |  |
| R-12 | `IdleExpiry.creates`, `IdleExpiry.rejects`, `IdleExpiry.withoutIdleExpiry` |  |
| R-13 | `UpgradeAndOperations.releasedMigrationsAcceptUpgrade` | the released build, see "Checks by hand" |
| R-14 | `VisitWriter.threadSurvivesFailure` |  |
