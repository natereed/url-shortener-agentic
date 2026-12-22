# Test report: URL shortener service

**Result: `mvn -q -B verify` passes. 335 tests ran, with 0 failures, 0 errors and 0 skipped, and no defects were found in the service.**

| Run | Tests | Result | Time |
|---|---|---|---|
| Before this stage | 273 | Passed (exit 0) | 53 s |
| With the new tests, run 1 | 335 | Passed (exit 0) | 54 s |
| With the new tests, run 2 (repeat, to look for flaky tests) | 335 | Passed (exit 0) | not measured |
| Final run, after rewording the check in `TraceabilityTest` | 335 | Passed (exit 0) | 58 s |

Environment: macOS, Temurin 25.0.5.1, Maven 3.9.16, Docker 29.10.2, PostgreSQL 17 (`postgres:17-alpine`, Testcontainers).
Only `src/test/` and this file changed.

## What was added

The existing tests already named every FR and M id, but some mitigations were checked only in part or only in unit
tests. These 62 tests close those gaps. Apart from `TraceabilityTest`, all run over HTTP against real PostgreSQL.

| Class | Tests | What it adds |
|---|---|---|
| `LinkJourneyTest` | 2 | Create, retry, redirect, statistics and delete as one journey; a link that expires by the clock, not by a database edit |
| `ConcurrencyTest` | 7 | Simultaneous requests over **two instances sharing one database**: unique codes, code squatting, one alias winner, duplicates, idempotent creates, deletes |
| `ThreatMitigationTest` | 45 | Rejected URLs and reserved aliases in every case; other keys' links in every state; revoked keys on every operation; keys searched for in every table; a real HTTP 500 |
| `ForgedClientTest` | 2 | Forged forwarding headers do not avoid the redirect limit; a rate-limited key is not leaked |
| `AbuseTest` | 5 | IPv6 /64 limits, the bucket bound, a full click queue, and failed inserts whose database error quotes the row |
| `TraceabilityTest` | 1 | Fails the build if an FR or M id is no longer named, or if a test is disabled or uses assumptions |

## Can the new tests fail?

Seven defects were put into a temporary copy of the service, one at a time. The new tests caught all seven.

| Seeded defect | Caught by |
|---|---|
| Redirect limit per full IPv6 address instead of per /64 | `AbuseTest.ipv6BlockSharesOneLimit` |
| Click writer logs the database's error message | `AbuseTest.failedInsertsLeakNothing` |
| Revoked keys still accepted | `ThreatMitigationTest.rejectsRevokedKey` |
| No lock around the duplicate check | `ConcurrencyTest.duplicatesMakeOneLinkPerKey` |
| No lock on the idempotency key | `ConcurrencyTest.idempotentCreatesMakeOneLinkPerKey`, `reusedKeyHasOneWinner` |
| Details do not check the owner | `ThreatMitigationTest.hidesOtherKeysLinksInEveryState` |
| `X-Forwarded-For` trusted from anyone | `ForgedClientTest.forgedAddressesShareOneLimit` |

## Load profile

`mvn test -Pload` is not part of `verify`. It was run once, with one million links and one million clicks, and passed.
Client and server shared one machine, so these figures are indicative only.

| Requirement | Target | Measured |
|---|---|---|
| NFR-20 redirects at 500/s | p95 50 ms, p99 100 ms | p95 3.2 ms, p99 7.9 ms |
| NFR-21 creates and details at 50/s | p95 200 ms | p95 17.2 ms (after a 2 s warm-up, whose p95 was 324.9 ms) |
| NFR-22 statistics over one million clicks | p95 1 s | p95 665 ms (20 requests) |

## Container image and Compose (NFR-29)

Added after the testing stage, because the release review found no evidence for NFR-29. Claude Code ran this check on
2026-12-22, on a clean clone of commit `ca23a3c`, with Docker 29.10.2 on macOS. The image was built with
`docker compose build --no-cache` and started with `docker compose up -d`. No other manual step was needed.

| Check | Result |
|---|---|
| Image build | Succeeded |
| `/actuator/health/readiness` | 200, about 7 s after start |
| Migrations V1 to V4 | All applied successfully |
| `/actuator/health` | 200 |
| Create a link with an alias | 201 |
| Follow it | 302 to the long URL |
| Details and statistics | 200 and 200; the click was counted |
| `docker compose stop` straight after 40 more clicks | Stopped in 1 s with exit code 143 (SIGTERM), not killed; all 41 clicks were in the database |
| Start again and follow the link | 302 |
| Delete the link, then follow it | 204, then 410 |
| Log | No errors. The only warning is springdoc's notice that `/v3/api-docs` is enabled |

## Known deviation from the contract

- **Encoded slashes:** a path with an encoded slash, such as `/a%2Fb` or `/a%252Fb`, gets 400 `malformed-request`. The
  contract gives 404 for malformed codes. The security configuration blocks these paths on purpose, as protection
  against path tricks. Observed on the running container on 2026-12-22. Not fixed.

## Not covered

- **NFR-29:** no automated test runs `docker compose up` or the Docker image. They were checked by hand; see
  "Container image and Compose".
- **M-46:** tests show that a host name in `X-Forwarded-For` is never used as the client address. They do not observe DNS traffic.
- **M-9:** the test watches one local listener. It does not monitor all outgoing connections.
- **Residual risks R-1 to R-11** in the threat model are accepted risks, not tested behaviour.

## Traceability

Entries are `Class.method`, without the `Test` suffix of the class. A test may cover only part of an id; together, the
tests in a row cover it, apart from the limits listed above.

### Functional requirements

| Id | Tests |
|---|---|
| FR-1 | `LinkJourney.createFollowMeasureDelete`, `CreateLink.createsLink` |
| FR-2 | `LinkJourney.createFollowMeasureDelete`, `CreateLink.createsLink`, `CreateLink.ignoresHost` |
| FR-3 | `LinkJourney.createFollowMeasureDelete`, `Codes.allowsAliases`, `CreateLink.usesAlias` |
| FR-4 | `Codes.allowsAliases`, `Codes.rejectsShape`, `CreateLink.rejectsAlias` |
| FR-5 | `Codes.rejectsReserved`, `CreateLink.rejectsAlias`, `ThreatMitigation.rejectsReservedAliases` |
| FR-6 | `Concurrency.codesAreUniqueDespiteSquatting`, `Concurrency.aliasHasOneWinner`, `CreateLink.aliasIsNeverReleased`, `CreateLink.concurrentAlias` |
| FR-7 | `LinkJourney.expiresByItself`, `CreateLink.storesExpiry` |
| FR-8 | `CreateLink.rejectsExpiry` |
| FR-9 | `Startup.restarts` |
| FR-10 | `Concurrency.duplicatesMakeOneLinkPerKey`, `LinkJourney.expiresByItself`, `CreateLink.returnsDuplicate`, `CreateLink.concurrentDuplicates` |
| FR-11 | `Concurrency.duplicatesMakeOneLinkPerKey`, `LinkJourney.expiresByItself`, `CreateLink.createsWhenNotDuplicate` |
| FR-12 | `CreateLink.rejectsUrl`, `UrlPolicy.rejectsSchemes`, `UrlPolicy.rejectsMalformed`, `ThreatMitigation.rejectsDangerousUrls` |
| FR-13 | `CreateLink.limitsUrlLength`, `UrlPolicy.limitsLength` |
| FR-14 | `CreateLink.rejectsUrl`, `UrlPolicy.rejectsUserInfo`, `ThreatMitigation.rejectsDangerousUrls` |
| FR-15 | `CreateLink.rejectsUrl`, `UrlPolicy.rejectsOwnHost`, `UrlPolicy.comparesWholeHost`, `ThreatMitigation.rejectsDangerousUrls` |
| FR-16 | `CreateLink.returnsDuplicate`, `UrlPolicy.normalizes` |
| FR-17 | `Concurrency.idempotentCreatesMakeOneLinkPerKey`, `LinkJourney.createFollowMeasureDelete`, `Idempotency.replays`, `Idempotency.replaysAfterExpiry`, `Idempotency.replaysExisting`, `Idempotency.forgetsAfterRetention` |
| FR-18 | `Concurrency.reusedKeyHasOneWinner`, `Idempotency.rejectsDifferentBody` |
| FR-19 | `Concurrency.idempotentCreatesMakeOneLinkPerKey`, `Concurrency.reusedKeyHasOneWinner`, `Idempotency.concurrentRetries`, `Idempotency.reportsInProgress` |
| FR-20 | `Concurrency.idempotentCreatesMakeOneLinkPerKey`, `Idempotency.scopesToApiKey` |
| FR-21 | `Concurrency.codesAreUnique`, `Codes.encodes`, `Codes.rejectsNegative`, `CreateLink.createsLink` |
| FR-22 | `Startup.restarts`, `Codes.encodes`, `DetailsAndDelete.sequenceStart` |
| FR-23 | `Concurrency.codesAreUniqueDespiteSquatting`, `CreateLink.skipsTakenCodes` |
| FR-24 | `CreateLink.skipsReservedWords` |
| FR-25 | `CreateLink.usesAlias`, `Redirect.caseSensitive` |
| FR-26 | `Concurrency.codesAreUnique`, `LinkJourney.createFollowMeasureDelete`, `Redirect.redirects` |
| FR-27 | `Redirect.reportsMissingAndGone` |
| FR-28 | `LinkJourney.expiresByItself`, `Redirect.reportsMissingAndGone` |
| FR-29 | `Concurrency.concurrentDeletes`, `LinkJourney.createFollowMeasureDelete`, `Redirect.reportsMissingAndGone` |
| FR-30 | `LinkJourney.createFollowMeasureDelete`, `Redirect.redirects` |
| FR-31 | `LinkJourney.createFollowMeasureDelete`, `DetailsAndDelete.showsDetails` |
| FR-32 | `LinkJourney.createFollowMeasureDelete`, `LinkJourney.expiresByItself`, `DetailsAndDelete.showsStatus` |
| FR-33 | `Concurrency.concurrentDeletes`, `LinkJourney.createFollowMeasureDelete`, `DetailsAndDelete.deletes` |
| FR-34 | `Concurrency.concurrentDeletes`, `DetailsAndDelete.deletes` |
| FR-35 | `Stats.hidesOtherOwners`, `DetailsAndDelete.hidesOtherOwners` |
| FR-36 | `Stats.hidesOtherOwners`, `DetailsAndDelete.hidesOtherOwners`, `ThreatMitigation.hidesOtherKeysLinksInEveryState` |
| FR-37 | `LinkJourney.expiresByItself`, `ClickQueue.queuesReducedClicks`, `Stats.fullFlow`, `Redirect.reportsClicks`, `Abuse.limitedRequestsAreNotCounted` |
| FR-38 | `ClickQueue.waitsForBatch`, `ClickWriter.writesBatches` |
| FR-39 | `ClickQueue.dropsWhenFull`, `ClickQueue.staysBoundedUnderConcurrency`, `Abuse.fullQueueDropsClicks` |
| FR-40 | `ClickPrivacy.keepsReferrerHost`, `ClickQueue.queuesReducedClicks`, `Stats.keepsNoPersonalData`, `Stats.schema`, `Abuse.failedInsertsLeakNothing` |
| FR-41 | `ClickPrivacy.hashesVisitors` |
| FR-42 | `LinkJourney.createFollowMeasureDelete`, `Stats.fullFlow` |
| FR-43 | `StatsPeriod.accepts`, `Stats.limitsPeriod` |
| FR-44 | `LinkJourney.createFollowMeasureDelete`, `StatsPeriod.accepts`, `Stats.defaults` |
| FR-45 | `StatsPeriod.rejects`, `Stats.rejectsInvalidPeriods`, `ThreatMitigation.rejectsLongPeriodWithoutQuery` |
| FR-46 | `LinkJourney.createFollowMeasureDelete`, `Stats.limitsPeriod`, `Stats.defaults` |
| FR-47 | `LinkJourney.createFollowMeasureDelete`, `Stats.topReferrers` |
| FR-48 | `LinkJourney.createFollowMeasureDelete`, `Stats.limitsPeriod` |
| FR-49 | `LinkJourney.createFollowMeasureDelete`, `LinkJourney.expiresByItself`, `Stats.outlivesLink` |
| FR-50 | `Stats.hidesOtherOwners`, `Authentication.requiresKey`, `ThreatMitigation.rejectsRevokedKey` |
| FR-51 | `Startup.restarts`, `ApiKeys.parses` |
| FR-52 | `RateLimit.limitsApiKeys`, `RateLimiter.limits`, `ForgedClient.limitedKeyIsNotLeaked` |
| FR-53 | `RateLimit.limitsClients`, `RateLimiter.limits`, `Abuse.ipv6BlockSharesOneLimit`, `ForgedClient.forgedAddressesShareOneLimit` |
| FR-54 | `ErrorsAndOperations.framework`, `ErrorsAndOperations.malformedHttp`, `ThreatMitigation.hidesInternalsOfServerErrors` |
| FR-55 | `StatsPeriod.rejects`, `CreateLink.rejectsAlias`, `CreateLink.rejectsUrl`, `CreateLink.reportsAllFields`, `Idempotency.rejectsInvalidKey` |
| FR-56 | `OpenApiExport.exportsAndMatchesContract` |

### Threat mitigations

| Id | Tests |
|---|---|
| M-1 | `CreateLink.rejectsUrl`, `UrlPolicy.rejectsSchemes`, `ThreatMitigation.rejectsDangerousUrls` |
| M-2 | `CreateLink.rejectsUrl`, `UrlPolicy.rejectsMalformed`, `ThreatMitigation.rejectsDangerousUrls` |
| M-3 | `CreateLink.rejectsUrl`, `UrlPolicy.rejectsUserInfo`, `ThreatMitigation.rejectsDangerousUrls` |
| M-4 | `Redirect.redirects` |
| M-5 | `CreateLink.rejectsUrl`, `UrlPolicy.rejectsOwnHost`, `ThreatMitigation.rejectsDangerousUrls` |
| M-6 | `CreateLink.rejectsUrl`, `UrlPolicy.rejectsControlCharacters`, `ThreatMitigation.rejectsDangerousUrls` |
| M-7 | `Redirect.keepsLineBreaksEncoded` |
| M-8 | `CreateLink.ignoresHost` |
| M-9 | `CreateLink.neverFetches` |
| M-10 | `CreateLink.neverFetches`, `UrlPolicy.acceptsAnyHost` |
| M-11 | `Codes.rejectsReserved`, `CreateLink.rejectsAlias`, `ThreatMitigation.rejectsReservedAliases` |
| M-12 | `ErrorsAndOperations.routesAreReserved` |
| M-13 | `CreateLink.skipsReservedWords` |
| M-14 | `Concurrency.codesAreUniqueDespiteSquatting`, `CreateLink.skipsTakenCodes` |
| M-15 | `CreateLink.aliasIsNeverReleased` |
| M-16 | `RateLimit.limitsClients` |
| M-17 | `Redirect.reportsMissingAndGone` |
| M-18 | `Redirect.redirects` |
| M-19 | `DetailsAndDelete.hidesOtherOwners`, `ThreatMitigation.hidesOtherKeysLinksInEveryState` |
| M-20 | `Stats.hidesOtherOwners`, `ThreatMitigation.hidesOtherKeysLinksInEveryState` |
| M-21 | `Stats.rejectsInvalidPeriods` |
| M-22 | `DetailsAndDelete.protectsOtherOwners`, `ThreatMitigation.hidesOtherKeysLinksInEveryState` |
| M-23 | `Concurrency.duplicatesMakeOneLinkPerKey`, `Concurrency.idempotentCreatesMakeOneLinkPerKey`, `CreateLink.createsWhenNotDuplicate`, `Idempotency.scopesToApiKey` |
| M-24 | `Authentication.storesOnlyHashes`, `ThreatMitigation.noTableContainsAKey` |
| M-25 | `Startup.rejectsWeakSecrets`, `ApiKeys.rejects` |
| M-26 | `ErrorsAndOperations.keepsSecretsOut`, `ForgedClient.limitedKeyIsNotLeaked` |
| M-27 | `Authentication.ignoresQueryKey` |
| M-28 | `Startup.rejectsWeakSecrets`, `ApiKeys.rejects` |
| M-29 | `Startup.restarts`, `Authentication.requiresKey`, `Authentication.pathVariants`, `ThreatMitigation.rejectsRevokedKey` |
| M-30 | `ApiKeys.shortKeyNeedsNoQuery` |
| M-31 | `RateLimit.limitsClients`, `Abuse.ipv6BlockSharesOneLimit` |
| M-32 | `ClientIpResolver.ignoresUntrusted`, `ForgedClient.forgedAddressesShareOneLimit` |
| M-33 | `RateLimit.limitsClients`, `ClientIpResolver.takesRightmostUntrusted` |
| M-34 | `RateLimit.limitsApiKeys`, `ForgedClient.limitedKeyIsNotLeaked` |
| M-35 | `RateLimiter.groupsAddresses`, `Abuse.ipv6BlockSharesOneLimit` |
| M-36 | `RateLimiter.boundsBuckets`, `RateLimiter.evictsFullBucketsFirst`, `Abuse.servesMoreClientsThanBuckets` |
| M-37 | `Stats.outlivesLink`, `Abuse.limitedRequestsAreNotCounted` |
| M-38 | `ClickQueue.dropsWhenFull`, `Abuse.fullQueueDropsClicks` |
| M-39 | `Stats.fullFlow` |
| M-40 | `ClickPrivacy.rejectsInvalidReferrers`, `ClickPrivacy.rejectsLongHosts`, `Stats.storesPoisonedReferrers` |
| M-41 | `ClickPrivacy.keepsReferrerHost`, `Stats.fullFlow` |
| M-42 | `Startup.restarts`, `Startup.packagesNoDevelopmentValues` |
| M-43 | `Startup.requiresSettings` |
| M-44 | `Startup.restarts` |
| M-45 | `Startup.restarts` |
| M-46 | `ClientIpResolver.neverResolvesNames` |
| M-47 | `ErrorsAndOperations.limitsBody` |
| M-48 | `RateLimit.closesSlowConnections` |
| M-49 | `CreateLink.limitsUrlLength`, `UrlPolicy.limitsLength` |
| M-50 | `Concurrency.duplicatesMakeOneLinkPerKey`, `CreateLink.concurrentDuplicates` |
| M-51 | `StatsPeriod.rejects`, `Stats.rejectsInvalidPeriods`, `ThreatMitigation.rejectsLongPeriodWithoutQuery` |
| M-52 | `StatsPermits.limits`, `Stats.slowDatabase` |
| M-53 | `ErrorsAndOperations.requestIds` |
| M-54 | `ErrorsAndOperations.structuredLogs` |
| M-55 | `ErrorsAndOperations.keepsSecretsOut`, `ClickWriter.dropsFailingBatch`, `Stats.keepsNoPersonalData`, `Abuse.failedInsertsLeakNothing` |
| M-56 | `ErrorsAndOperations.keepsSecretsOut`, `ThreatMitigation.hidesInternalsOfServerErrors` |
| M-57 | `ErrorsAndOperations.metrics`, `Abuse.failedInsertsLeakNothing` |
| M-58 | `Startup.rejectsWeakSecrets` |
| M-59 | `ClickPrivacy.hashesVisitors` |
| M-60 | `Stats.keepsNoPersonalData` |
| M-61 | `DatabaseOutage.survivesOutage`, `ErrorsAndOperations.framework`, `ErrorsAndOperations.malformedHttp`, `Problems.hidesInternals`, `ThreatMitigation.hidesInternalsOfServerErrors` |
| M-62 | `ErrorsAndOperations.actuator` |
| M-63 | `ErrorsAndOperations.actuator` |
| M-64 | `ErrorsAndOperations.structuredLogs` |
| M-65 | `Authentication.counts401` |
| M-66 | `Idempotency.sqlMetacharacters` |
