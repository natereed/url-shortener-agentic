# Operating the URL shortener

For whoever deploys the service or is on call for it. Settings are described in the
[README](README.md#configuration); values below are the defaults.

**On call?** Go to the [runbook](#runbook). **Harmful link reported?** Go straight to
[blocking it](#a-harmful-link-is-reported).

Run every `docker compose` command in the `service/` folder, where `compose.yaml` is.

**Contents:** [Deployment checklist](#deployment-checklist) · [Health](#health-and-readiness) ·
[Metrics and alerts](#metrics-and-alerts) · [Logs](#logs) · [Blocking](#blocking-links-and-api-keys) ·
[Backups](#backups) · [Migrations](#migrations) · [Upgrading to 1.2](#upgrading-from-11-to-12) ·
[Rolling back to 1.1](#rolling-back-to-11) · [Upgrading to 1.1](#upgrading-from-10-to-11) ·
[Rolling back to 1.0](#rolling-back-to-10) · [Scaling limits](#scaling-limits) ·
[Lost clicks](#how-clicks-are-lost) · [Early idle expiry](#how-links-in-use-can-expire-early) ·
[Runbook](#runbook)

## What to know first

- **Everything needs PostgreSQL.** There is no cache, so without the database even redirects fail (503).
- **Clicks wait in memory.** A crash loses the clicks that are not written yet.
- **Visits to links with idle expiry wait in memory** too, separately from clicks. If they cannot be
  stored for about as long as the grace period (10 minutes),
  [links in use can expire](#how-links-in-use-can-expire-early).
- **Rate limits are in memory** too. They are per instance and reset at restart.
- **Blocks are in the database,** so they apply to every 1.2 instance at once. **Instances of 1.1 ignore
  them**, during an upgrade and after a rollback.
- **Nothing is ever cleaned up** except expired idempotency records, once an hour. Links, clicks and block
  records only grow.

## Deployment checklist

- [ ] Set `SHORTENER_TRUSTED_PROXIES` to your proxy's addresses. Without it, all visitors share one rate limit.
- [ ] Block `/actuator/` and `/v3/` from the internet at the proxy. They are public and not rate-limited.
- [ ] Restrict `/api/v1/operator` to the internal network at the proxy. It has no rate limit, and one operator
      key can block or unblock everything. Make the proxy normalize paths before it compares them, because the
      service also accepts spellings such as `/api/v1/%6Fperator/links` and `/api/v1/operator;x/links`. (These
      need an operator key too.)
- [ ] Set `SHORTENER_OPERATOR_KEYS` to the same list on every instance, with one
      [operator key](README.md#operator-keys) per person. Make sure whoever is on call has their key and can
      reach the operator paths. Without a key, nobody can block a link.
- [ ] Let requests to the operator paths run longer than `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` (60 s) at the proxy.
- [ ] Terminate TLS at the proxy. The service is configured for plain HTTP only.
- [ ] Allow at least **75 seconds** to stop. Shutdown takes up to 35 s for running requests, then up to
      30 s (`SHORTENER_CLICK_DRAIN_LIMIT`) for queued clicks and waiting visits, which are written at the
      same time. Spring waits at most 35 s for this and then closes the database pool, so a higher limit
      only helps if you also raise `SPRING_LIFECYCLE_TIMEOUTPERSHUTDOWNPHASE`. That setting applies to
      both steps, so allow more than twice its value to stop.
- [ ] Set the same `SHORTENER_IDLE_EXPIRY_GRACE_PERIOD` on every instance, and keep the instances' clocks
      synchronized. [Choose it](#choosing-the-grace-period) to outlast your usual database problems.
- [ ] Set a restart policy. The process exits if the database is unreachable at startup, and
      `compose.yaml` has no restart policy.
- [ ] Set a container memory limit. The JVM heap may use 75% of it.
- [ ] Store the visitor-hash salt, API keys and operator keys in a secret store. None can be recovered from the
      database.
- [ ] Set up backups. The repository has none.

## Health and readiness

| Endpoint | Checks | Use it for |
|---|---|---|
| `/actuator/health/liveness` | Only the process itself | Deciding when to restart |
| `/actuator/health/readiness` | Accepting traffic, and the database | Deciding when to send traffic |
| `/actuator/health` | Everything, including the database | Looking by hand |

Each answers 200 when healthy and 503 when not, without details.

- **Do not use `/actuator/health` for liveness.** A database outage would restart every instance,
  which does not help and loses queued clicks and waiting visits.
- **Give the readiness probe a timeout of about 3 seconds.** It needs a database connection, and may
  wait 1 second (`SHORTENER_DB_POOL_TIMEOUT`) to get one. An exhausted pool therefore also fails readiness.
- In a database outage all instances become unready together, so visitors may see the load balancer's
  error page instead of the service's 503.
- When told to stop, an instance stops accepting connections at once. Remove it from the load balancer
  first if you can.
- The Docker image defines no health check of its own.

## Metrics and alerts

`/actuator/prometheus` serves metrics on the same port as the API. All values are per instance.

| Metric | Meaning |
|---|---|
| `shortener_clicks_dropped_total{reason}` | Clicks lost: `queue_full`, `insert_failed` or `shutdown` |
| `shortener_clicks_written_total` | Clicks stored |
| `shortener_click_queue_depth` | Clicks waiting. The capacity is 10,000 |
| `shortener_visits_waiting` | Links with idle expiry whose latest visit is not stored yet. One per link, however often it is visited |
| `shortener_visits_oldest_age_seconds` | How long the oldest of these visits has waited, or 0. Normally about a second. Compare it with the grace period |
| `shortener_visits_stored_total` | Updates of a link's latest visit. Lower than the number of visits, because each round stores only the latest |
| `shortener_visits_rejected_total` | Visits not stored because the link had expired or been blocked or deleted, or would expire within 5 seconds. An occasional one is normal |
| `shortener_redirects_total{outcome}` | Redirect requests: `redirected`, `not_found` or `gone`. Includes `HEAD`, which records no click |
| `shortener_rate_limited_total{limiter}` | Requests refused with 429: `api_key` or `redirect` |
| `http_server_requests_seconds_*` | Requests by status and route: count, total time and maximum |
| `hikaricp_connections_*` | Connection pool: active, idle, pending and so on |
| `jvm_*` | Memory, garbage collection and threads |

### Suggested alerts

The thresholds are starting points. Adjust them to your traffic.

| Alert | Expression | Go to |
|---|---|---|
| **Clicks dropped** | `sum by (reason) (increase(shortener_clicks_dropped_total[5m])) > 0` | [Clicks dropped](#clicks-are-dropped) |
| **Queue filling** | `shortener_click_queue_depth > 5000` for 1 min | [Clicks dropped](#clicks-are-dropped) |
| **Writer stopped** | `shortener_click_queue_depth > 0 and rate(shortener_clicks_written_total[5m]) == 0` for 5 min | [Writer stopped](#the-click-writer-has-stopped) |
| **Visits not stored** | `shortener_visits_oldest_age_seconds > 60` for 1 min. Make it urgent at half the grace period (`> 300`) | [Visits](#visits-are-not-stored) |
| **Server errors** | `sum(rate(http_server_requests_seconds_count{status=~"5.."}[5m])) / sum(rate(http_server_requests_seconds_count[5m])) > 0.01` for 5 min | [Outage](#the-database-is-down), [slow](#the-database-is-slow-or-the-pool-is-exhausted) |
| **Pool exhausted** | `hikaricp_connections_pending > 0` for 1 min | [Slow database](#the-database-is-slow-or-the-pool-is-exhausted) |
| **Not ready** | Readiness probe fails for 1 min | [Outage](#the-database-is-down) |
| **Many redirects refused** | `sum(rate(shortener_rate_limited_total{limiter="redirect"}[5m])) > 1` for 10 min | [Rate limits](#visitors-get-429) |
| **Possible code guessing** | `sum(rate(shortener_redirects_total{outcome="not_found"}[5m])) > 5` for 10 min | [Guessing](#someone-is-guessing-codes-or-keys) |

Also alert on the database's disk space, connections and backups, which the service does not report.

### What the metrics do not show

- **Latency percentiles.** The service publishes no histogram buckets, so p95 and p99 are not available
  from Prometheus. Measure them at the proxy, or enable Spring Boot's
  `management.metrics.distribution.percentiles-histogram` for `http.server.requests`.
- **Clicks dropped at shutdown.** `reason="shutdown"` rises after the web server has stopped, so
  Prometheus will not normally see it. Alert on the log message instead.
- **Visits lost at shutdown or in a crash.** No metric counts them. Shutdown logs
  `The latest visits to N links were not stored within the shutdown limit`; a crash logs nothing.
- **Links that expired through lack of use, and blocked links.** Their redirects count as `gone`, like all
  expired and deleted links.
- **Blocks and unblocks.** They have no metric of their own. Successful ones are in the [logs](#logs), and in
  `http_server_requests_seconds_count` under routes that start with `/api/v1/operator/`. Refused ones only
  count as 401, together with invalid API keys, and are not logged.
- **Clicks lost in a crash**, or that failed before they reached the queue. The latter log
  `Could not record a click`.
- **Refusals because too many creates or statistics requests are running.** They appear only as 503s.

## Logs

Logs go to standard output, one JSON object per line, in Elastic Common Schema (ECS) format. There is
no access log: ordinary reads, redirects and 4xx responses are not logged. Use the metrics or your
proxy's log for those.

Lines written during a request have a `requestId`, which equals the response's `X-Request-Id`:

```sh
docker compose logs --no-log-prefix shortener | grep '<request id>'
```

| Message | Meaning |
|---|---|
| `Link created` | Has `action` (`link.create`), `code`, `apiKeyName` and `destinationHost` |
| `Link deleted` | Has `action` (`link.delete`), `code` and `apiKeyName`. Also logged when the link was already deleted |
| `Block confirmed` | An operator blocked something. Has `action` (`link.block` or `key.block`), `code` or `apiKeyName`, `operatorName`, and `changed`, which is false if it was already blocked |
| `Unblock confirmed` | The same for `link.unblock` and `key.unblock` |
| `Provisioned N API keys and revoked M` | Startup. Check M after changing keys |
| `SHORTENER_API_KEYS is empty, so API keys are unchanged` | Startup. Harmless only if intended |
| `SHORTENER_OPERATOR_KEYS is empty, so nobody can block or unblock links` | Startup. Everything else works |
| `Deleted N expired idempotency records` | Hourly cleanup |
| `Could not delete expired idempotency records after deleting N: …` | Cleanup failed. It runs again an hour later |
| `The database is unavailable or too slow: …` | A request got 503 because of the database. Also logged when an operator action exceeds its time limit or waits too long for another action on the same target |
| `Dropped N clicks after 3 failed inserts: …` | Clicks lost, `insert_failed` |
| `Dropped N clicks that were not written within the shutdown limit` | Clicks lost, `shutdown` |
| `Could not record a click: …` | One click lost. The redirect still worked |
| `Could not store visits, will keep trying: …` | Storing visits failed. Logged once when it starts failing, not every second. Nothing is lost yet |
| `Visits are being stored again` | The end of that failure |
| `The latest visits to N links were not stored within the shutdown limit` | Visits lost at shutdown. Those links may expire early |
| `Unexpected error` | A request got 500. Has a stack trace. Please report it as a bug |

Dropping clicks because the queue is full is **not** logged, only counted.

The service is written to keep API keys, operator keys, the reasons for blocks, full URLs, IP addresses, user
agents and full referrers out of its logs. For this reason `application.yaml` holds two Tomcat loggers at
`WARN`. Do not lower them in production, because they can quote API keys.

**Keep the block and unblock lines at least as long as your backups.** After a [restore](#restore) they are the
only list of blocks to repeat. Consider sending them to your team's channel as well, because nothing else
reports a misused operator key.

## Blocking links and API keys

An operator can stop a link, or everything an API key has created and will create. The
[runbook](#a-harmful-link-is-reported) has the steps, and the [README](README.md#operator-api) the requests and
responses.

**What a block does**

- **Visitors** get the same 410 as for an expired or deleted link.
- **The owner** sees the status `blocked`, but no reason, and is not notified. A blocked key still
  authenticates and creates links, which do not redirect.
- **A link block and a key block are independent.** A link redirects again only when neither is left.
- **A key block belongs to the key's name.** It survives replacing, revoking and re-adding the key. It does not
  cover a new name that you give to the same client.
- **Each action has a time limit** of 5 seconds, or `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` for unblocking a key.
  An action and its record are stored together or not at all.

**What a block does not do**

- **It covers a link or a key, not a site.** Another key can shorten the same URL again, and that link works.
  After a link block, the same key can also do so with an alias or a slightly different URL, or by deleting the
  blocked link first. The same happens once the blocked link's `expiresAt` has passed. A key block stops all of
  that key's links.
- **It does not work on 1.1.** Do not rely on a block until every instance runs 1.2.
- **It does not interrupt redirects** that were already in progress when it was confirmed.
- **It does not free the code.** The code or alias stays taken.

**Records.** Every successful action is kept forever in the table `block_records`, with the time, the operator
key's name and the reason. The API shows them per link or key and has no list of all blocks. To list the blocks
in force, use the database:

```sql
SELECT 'link' AS kind, l.code AS target, k.name AS api_key, l.blocked_at
FROM links l JOIN api_keys k ON k.id = l.api_key_id WHERE l.blocked_at IS NOT NULL
UNION ALL
SELECT 'key', name, name, blocked_at FROM api_keys WHERE blocked_at IS NOT NULL
ORDER BY blocked_at;
```

It reads all of `links`, so it can take a while on a large database.

**Changing operator keys.** Change the list on every instance and restart them all. A withdrawn key works on
each instance until that instance has restarted. A name has one key at a time, so to replace a key without a
gap, add the new one under a second name first.

## Backups

All lasting state is in PostgreSQL. Back up the whole database, including the `link_code_seq` sequence
and Flyway's `flyway_schema_history` table. Store these secrets separately, because the backup does not
contain them: the visitor-hash salt, the API keys (only their hashes are in the database) and the operator keys.

With managed PostgreSQL, prefer its continuous backups with point-in-time recovery. For the Compose
setup:

```sh
docker compose exec -T postgres pg_dump -U shortener -d shortener -Fc > shortener.dump
```

### Restore

> A restore from an older backup forgets the links created since. Without step 3, their codes will be
> **given to new links**, so short URLs already in circulation would lead to someone else's destination.
>
> It also forgets the blocks made since. Without step 6, **harmful links redirect again**. A failover that loses
> recent data has the same effect.

1. Stop every instance of the service: `docker compose stop shortener`.
2. Restore the database:

   ```sh
   docker compose exec -T postgres pg_restore -U shortener -d shortener --clean --if-exists < shortener.dump
   ```

3. Move the code sequence past every code that was issued after the backup. Choose a margin well above
   the number of links created since then; unused codes cost nothing.

   ```sh
   docker compose exec postgres psql -U shortener -d shortener \
     -c "SELECT setval('link_code_seq', (SELECT last_value FROM link_code_seq) + 100000);"
   ```

   Lost aliases can also be claimed again. The `Link created` log lines show which codes were issued.
4. Run `VACUUM ANALYZE;` in the same way. Statistics queries are slow without it.
5. Start the service with the **original salt** and the intended `SHORTENER_API_KEYS`, but keep visitors away
   from it for now. The restore also brought back old key hashes and revoked keys; a non-empty list corrects them
   at startup.
6. Repeat the blocks and unblocks made after the backup, in order. Find them in the logs by the actions
   `link.block`, `key.block`, `link.unblock` and `key.unblock`. The reasons are not in the log, so refer to the
   restore in the new ones. A link that was created after the backup is gone and gives 404. An action that ended
   in 503 is not in the log even if it took effect, so ask the operators about those.
7. Check readiness, follow a known link, and let visitors in.

Visits made after the backup are lost too, so links with idle expiry go back to an older deadline and
some that are in use may have expired. A [longer grace period](#choosing-the-grace-period), at least as
long as the time since the backup, keeps them working until they are visited again.

Practise this on a copy before you need it.

## Migrations

Flyway applies the scripts in `service/src/main/resources/db/migration` at startup, before the service accepts
requests. If one fails, the process exits.

| Version | Creates |
|---|---|
| V1 | `api_keys` |
| V2 | `links` and the `link_code_seq` sequence |
| V3 | `idempotency_keys` |
| V4 | `click_events` and its statistics index |
| V5 (1.1) | The index `links_dedupe_fragment_idx` on `links`, for finding duplicates by fragment |
| V6 (1.1) | `idle_expiry_days` and `last_visited_at` on `links`, with a check on the first, and `idle_expiry_days` and `idle_expiry_days_valid_for` on `idempotency_keys` |
| V7 (1.2) | `blocked_at` on `links` and `api_keys`, and the table `block_records` with two indexes |

- **There are no down migrations.** Going back to [1.1](#rolling-back-to-11) or [1.0](#rolling-back-to-10)
  needs none, but blocked links need attention first. To undo a schema change, restore a backup or write a new
  migration. Back up first.
- **Never edit an applied script.** Flyway compares checksums and refuses to start.
- **Slow migrations fail.** They use the service's connections, which give up after 10 seconds without
  a reply (`SHORTENER_DB_SOCKET_TIMEOUT`). Building an index on a large table can take longer, so raise
  the timeout for that deployment.
- **Old instances keep running** during a rolling deployment, so a new migration must work with the
  previous version of the code.

To see what has been applied:

```sql
SELECT installed_rank, version, description, success FROM flyway_schema_history ORDER BY installed_rank;
```

## Upgrading from 1.1 to 1.2

The first 1.2 instance to start applies V7. It blocks nothing and changes no existing row, and there is no manual
data step. 1.1 instances can keep running meanwhile, but they ignore blocks.

Coming from 1.0? The first 1.2 instance then applies V5 and V6 too, so also read
[Upgrading from 1.0 to 1.1](#upgrading-from-10-to-11). Like 1.1, 1.0 ignores blocks.

### What V7 does to a busy database

V7 changes only table definitions, so the size of the tables does not matter. It needs `links`, and then also
`api_keys`, for itself for a moment.

- **While it waits,** everything that uses these tables waits behind it: at most about 2 seconds for each
  table, so 4 seconds in total for redirects. Queries give up after 2 seconds, so some requests can get 503.
- **If it waits longer than 2 seconds** for either table, because of a long query or an open transaction, it
  fails with `lock timeout` in the log. The new instance exits, the migration is rolled back, and it runs again
  at the next start. 1.1 keeps running.
- **A running `pg_dump` has the same effect** as a long query, so let the backup finish first.

### Order of deployment

1. **Tell API clients** that `status` can have the new value `blocked`. A client that accepts only the three old
   values can fail on it.
2. Create an [operator key](README.md#operator-keys) for each operator, and restrict `/api/v1/operator` at the
   proxy. See the [checklist](#deployment-checklist).
3. **Back up** the database, and wait until the backup has finished.
4. Look for long-running queries and open transactions, and end them or let them finish.
5. Start **one** 1.2 instance with `SHORTENER_OPERATOR_KEYS` and wait for its readiness. The migration is then
   done.
6. Replace the other instances, with the same `SHORTENER_OPERATOR_KEYS`.
7. Have each operator look up a link, as in step 3 of [the runbook](#a-harmful-link-is-reported). This checks
   their key and their access, and changes nothing.
8. **Only when no 1.1 instance is left**, rely on blocks. Those made earlier are stored and now work everywhere.

While both versions run:

| Situation | What happens |
|---|---|
| A visitor of a blocked link reaches 1.1 | **It redirects.** Its details on 1.1 show `active` |
| An operator request reaches 1.1 | 401 or 404, never 200, so it cannot look like a confirmation. Send it to a 1.2 instance |
| A blocked key creates a link on 1.1 | The link is blocked on 1.2 at once |
| A link with idle expiry is blocked and passes its deadline, and its URL is shortened again on 1.1 | 1.1 creates a **second link, which redirects** on both versions. Block it too |
| A link is unblocked | It works on both versions |

## Rolling back to 1.1

Deploy 1.1 and **leave the schema as it is**. 1.1 does not use the new columns and table, and names its own
columns in every statement. Flyway by default accepts migrations that are newer than the ones it knows.

> **1.1 ignores blocks, so every blocked link would redirect again.** If anything is blocked, follow the steps
> below. Try them on a copy of the database before you upgrade production.

1. Ask the operators not to block or unblock anything until the rollback is done.
2. **Before the first 1.1 instance starts**, run this from a [database prompt](#runbook). It saves the expiry of
   each blocked link and then expires the link, so that 1.1 answers 410 as well:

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

3. Remove blocked keys from `SHORTENER_API_KEYS`, because on 1.1 their new links redirect. At least one other key
   must remain, because an empty list changes nothing. The owners then cannot manage their links.
4. Replace all instances.
5. Run the statement again, to catch links that were created or blocked meanwhile. Repeating it is safe. If a
   blocked key has to stay in the list, repeat it regularly.
6. Follow a blocked link and expect 410.

**While 1.1 runs**

- **Owners** see `expired` and an `expiresAt` in the year 2000 for stopped links. They can shorten the URL again,
  and the new link redirects.
- **There is no operator API.** To stop another link, mark it as blocked, and then run the statement in step 2
  again. For a key, use `UPDATE api_keys` and `name = '<name>'` instead.

  ```sql
  UPDATE links SET blocked_at = now() WHERE code = '<code>' AND blocked_at IS NULL;
  ```

- **Unblocking has to wait** until you run 1.2 again.
- **Keep the table `stopped_links`.** It is the only copy of the original expiries.

**Upgrading again.** Deploy 1.2 as before. V7 is not repeated, and the blocks are still stored. Once **every**
instance runs 1.2:

1. Restore the expiries. The links stay blocked:

   ```sql
   BEGIN;
   UPDATE links l SET expires_at = s.expires_at FROM stopped_links s WHERE s.link_id = l.id;
   DROP TABLE stopped_links;
   COMMIT;
   ```

2. Repeat the blocks that you made by SQL through the operator API, so that they have a record.
3. Put the removed API keys back in the list if they should authenticate.

## Upgrading from 1.0 to 1.1

The first 1.1 instance to start applies V5 and V6. No existing row is changed, and there is no manual
data step. 1.0 instances can keep running meanwhile.

### What the migrations do to a busy or large database

| | V5: new index | V6: new columns |
|---|---|---|
| **Work** | Reads all of `links` and writes an index. Takes longer the more links there are | Changes only table definitions. Existing rows are neither rewritten nor checked, so size does not matter |
| **Blocks** | Creating new links and deleting links, until the index is built. Redirects, details, statistics and click writing continue | First everything that uses `idempotency_keys`, then also everything that uses `links`, redirects included. Only for a moment once it has both locks |
| **Clients of 1.0 see** | If it takes long: 503 for deletes after 2 s and for creates after 5 s | A pause while V6 waits for its locks: up to about 2 s for redirects and other requests, and 4 s for creates with an `Idempotency-Key`. Under heavy traffic the paused requests can use up the connection pool, and others then get 503 |
| **Fails if** | It takes longer than `SHORTENER_DB_SOCKET_TIMEOUT` (10 s) | A long query or open transaction on either table keeps it waiting for more than 2 s: `lock timeout` in the log |

After a failure the new instance exits, that migration is rolled back, and it runs again at the next
start. If V6 fails, V5 stays applied. 1.0 keeps running in either case.

**How long V5 takes** depends on the number of links and on your database server, so time it on a copy of
your database. For a large `links` table:

- Raise `SHORTENER_DB_SOCKET_TIMEOUT` well above the measured time, for example to `10m`, on the first
  1.1 instance only. Restart that instance with the normal value afterwards.
- Choose a quiet time, because creates and deletes fail while the index is built.
- Pause automatic restarts for this instance. Otherwise each failed attempt blocks creates again.
- After a timeout, PostgreSQL may go on building the index, and blocking creates, although the instance
  has exited. Find the query as in [the runbook](#the-database-is-slow-or-the-pool-is-exhausted) and end
  it before you try again.
- **Do not create the index by hand beforehand.** V5 would then fail because it already exists.
- Allow disk space for it: by estimate about 100 MB per million links, more with long fragments.

### Order of deployment

1. **Back up** the database.
2. Look for long-running queries and open transactions, and end them or let them finish.
3. Start **one** 1.1 instance and wait for its readiness. The migrations are then done.
4. Replace the other instances.
5. **Only when no 1.0 instance is left**, let clients use `idleExpiryDays`. 1.0 ignores the field, does
   not record visits, and redirects even after a link has idled out. A visit that 1.0 serves therefore
   does not keep a link alive.
6. Add the [alert](#suggested-alerts) for visits that are not stored.

While both versions run:

- 1.0 still returns an existing link for a URL that differs only in the fragment. 1.1 does not. Links that
  1.0 creates in this time work correctly in 1.1.
- Both use the same lock for duplicates, so they do not create two links for the same URL.
- A create with an `Idempotency-Key` can be retried on either version. If 1.0 answered the original
  request, 1.1 cannot tell whether a retry has a different `idleExpiryDays`, and returns the original
  response instead of 422. This ends when 1.0's records expire (24 hours).

Links that 1.0 returned for the wrong fragment are not repaired. The client must shorten the URL again,
without the old `Idempotency-Key`.

## Rolling back to 1.0

Deploy 1.0 and **leave the schema as it is**. 1.0 does not use the new index and columns, and names its
own columns in every statement. Flyway by default accepts migrations that are newer than the ones it knows.

If you come from 1.2, 1.0 ignores blocks too. First stop the blocked links as in
[Rolling back to 1.1](#rolling-back-to-11).

> Before you upgrade production, try the rollback with your own settings on a copy of the database.

| After the rollback | |
|---|---|
| Fragments | The bug is back. For URLs that differ only in the fragment, 1.0 returns the oldest link. Links created by 1.1 keep working |
| Links with idle expiry | They no longer expire through lack of use, and those that already had **work again**. A fixed expiry still applies |
| `idleExpiryDays` | Ignored in new requests and not shown |
| Visits | Not recorded as visits, only as clicks |
| `Idempotency-Key` | Creates that 1.1 completed can still be retried on 1.0, and the reverse after you upgrade again. 1.0 does not notice a different `idleExpiryDays` |

**Before you upgrade again**, [restore the visits from the clicks](#restoring-visits-from-clicks) while
1.0 is still running. Otherwise links that were in use under 1.0 can expire as soon as 1.1 starts.

## Scaling limits

You can run several instances against one database. The following does not scale with them.

### The single counter

All generated codes come from one PostgreSQL sequence, `link_code_seq`.

- Each new generated code needs at least one round trip to the primary database, so creates cannot be
  split across databases. Links with an alias, and creates that return an existing link, do not use it.
- Codes start at `1000`. There are about 14.5 million with four characters, then they get longer. They
  will not run out in practice.
- Numbers are skipped when a create fails or an alias already has the code. Gaps are normal.
- Codes can be guessed, and show how many links are being created.

### In-memory rate limits

- **Per instance:** with N instances, a client can get up to N times the limit. To enforce a total,
  divide the limits by N or limit at the proxy.
- **Reset at restart:** every client starts again with a full allowance.
- **Bounded:** each instance tracks 100,000 client addresses. Beyond that it forgets one, preferably a
  client that has not used any of its allowance, so an attacker with very many addresses can weaken the limit.

The limits on concurrent creates (10) and statistics requests (4, and 2 per key) are per instance too.

### In-memory click queue

Each instance has its own queue of 10,000 clicks and **one** writer thread, so a larger queue absorbs
longer bursts but does not write faster. At 500 redirects per second, 10,000 clicks is 20 seconds'
worth. More instances add more writers.

The design target is 500 redirects per second on one instance, with clicks stored within 5 seconds.

### In-memory visits

Each instance keeps the latest unstored visit of every link with idle expiry, and one thread stores them
every second. There is one entry per link, not per visit, and **no limit** on their number, because
dropping one could expire a link in use. During a long failure to store them, memory use grows with the
number of different links visited. A link that is in constant use is updated once a second by each instance.

### Database connections and size

- Each instance opens up to 20 connections. PostgreSQL allows 100 by default and reserves a few, so
  **four instances** is the most at default settings.
- Creates can hold 10 connections and statistics 4, which leaves 6 of the 20 for redirects, logins,
  clicks, visits and operator actions. Unblocking a key holds one for as long as it runs. If you raise those limits, raise the pool size as well.
- `click_events` grows by one row per click, forever. Statistics slow down with the number of clicks on
  the link in the period. The design target is one million clicks on one link in 30 days.

## How clicks are lost

| Cause | Counted as | Logged |
|---|---|---|
| The queue is full | `queue_full` | No |
| A batch fails 3 times | `insert_failed` | Yes |
| Shutdown runs out of time | `shutdown`, usually too late to be scraped | Yes |
| Recording fails before the queue | Not counted | Yes |
| Crash, `kill -9` or out of memory | **Not counted** | **No** |

Lost clicks cannot be recovered. The reverse is also possible: if a batch is saved but the reply is
lost, the retry stores it twice.

A lost click does not affect idle expiry. Visits are recorded separately.

## How links in use can expire early

A redirect notes the visit in memory, and a background thread stores it about a second later. If that
fails it tries again every second, without giving up. A link expires early only if its latest visit is
not stored before its idle deadline **plus the grace period**:

| Cause | Effect |
|---|---|
| Visits cannot be stored for about as long as the grace period | Links whose deadline falls in this time expire, although they are visited |
| The database or the whole service is down for longer than the grace period | The same, because nobody can visit the links and time still passes |
| Crash, `kill -9` or out of memory | Loses that instance's unstored visits, normally about a second's worth. This matters only for links that are not visited again before they expire |
| Shutdown runs out of time | The same, and it is logged |
| A 1.0 instance served the visit | It was never recorded as a visit |

A visit is stored only if the link will still be active 5 seconds later. With the one-second interval and
the time to write, count on the grace period **less about 8 seconds**.

### Choosing the grace period

`SHORTENER_IDLE_EXPIRY_GRACE_PERIOD` is 10 minutes by default and can be from `1m` to `30d`. Make it longer
than the database problems that links in use should survive. The cost is that unused links stay reachable
for that much longer.

It is read at startup and applies to every link with idle expiry, including existing ones:

- **Raising it** revives links that expired through lack of use within the added time. If the same URL has
  been shortened again since, two links for it are then active.
- **Lowering it** at once expires links that are past their deadline by more than the new value.
- **While instances have different values**, they disagree about links in between. Finish the deployment
  quickly.
- **For blocked links**, the value at the time of the unblock decides whether the link had already expired when it
  was blocked. After lowering it, a link that was blocked during its grace period can stay expired.

### Restoring visits from clicks

If clicks were stored but visits were not, this statement copies the time of each link's latest click. Use
it after early expiry, or before you upgrade again after a rollback. It revives links that expired early.

```sql
UPDATE links l SET last_visited_at = c.latest
FROM (SELECT link_id, max(clicked_at) AS latest FROM click_events GROUP BY link_id) c
WHERE c.link_id = l.id AND l.idle_expiry_days IS NOT NULL
  AND c.latest > COALESCE(l.last_visited_at, l.created_at);
```

It reads all of `click_events`, so it can take a while on a large database. Lost clicks cannot be
restored this way. As with raising the grace period, a URL that was shortened again can end up with two
active links.

## Runbook

The commands are for the Compose setup. Open a database prompt with
`docker compose exec postgres psql -U shortener -d shortener`.

### A harmful link is reported

**Target:** the block is confirmed within **one hour** of confirming the report. You need your operator key and
access to the operator paths, but not the database.

```sh
SERVICE=http://localhost:8080   # an address from which you can reach the operator paths
read -rs OPERATOR_KEY           # paste your key and press Enter; it is not shown
```

1. **Get the code:** the last part of the short URL, without anything from a `?` or `#` on. Upper and lower case
   matter.
2. **See where it leads,** without opening it. This records no click. The destination is in `Location`. A 410
   means that the link is already stopped.

   ```sh
   curl -sI "$SERVICE/<code>"
   ```

3. **Look the link up** to find its owner's key name and earlier blocks:

   ```sh
   curl -s "$SERVICE/api/v1/operator/links?code=<code>" -H "X-Operator-Key: $OPERATOR_KEY"
   ```

   If somebody has unblocked it before, read the reason in `records` first.
4. **Choose what to block:**

   | Situation | Block |
   |---|---|
   | One bad link, or a key that many people share | The link |
   | The key creates many harmful links, or shortens the URL again after a link block | The key, by the `keyName` from step 3. This stops **all** its links, good ones too |
   | You are not sure | The link now, then look into the key |

5. **Block it.** Give a reason with the report's number and without personal data:

   ```sh
   curl -i "$SERVICE/api/v1/operator/links/block" \
     -H "X-Operator-Key: $OPERATOR_KEY" -H 'Content-Type: application/json' \
     -d '{"code": "<code>", "reason": "Phishing page, report 4711"}'
   ```

   ```sh
   curl -i "$SERVICE/api/v1/operator/keys/block" \
     -H "X-Operator-Key: $OPERATOR_KEY" -H 'Content-Type: application/json' \
     -d '{"name": "<keyName>", "reason": "Used for phishing, report 4711"}'
   ```

6. **Check the confirmation.** Only a **200** confirms the block, with `"linkBlocked":true` for a link or
   `"blocked":true` for a key. Repeat step 2 and expect 410.
7. **Look for copies.** A block does not cover the site, so the same URL may have other links. Search the log for
   the destination's host in `Link created` lines, which also name the code and the API key, and block those too:

   ```sh
   docker compose logs --no-log-prefix shortener | grep 'Link created' | grep '<host>'
   ```

8. **Tell the owner** if they should know. The service does not notify them.

**If it does not work:**

| Result | Do this |
|---|---|
| 503 | The block is **not confirmed**. Wait 5 seconds and repeat it, which is harmless. If it goes on, see [the database is slow](#the-database-is-slow-or-the-pool-is-exhausted). Another action on the same link or key may also be running |
| 401 that asks for `X-Operator-Key` | The key is wrong or not in this instance's list. If you have none, add one to `SHORTENER_OPERATOR_KEYS`, restart one instance and send the request to it |
| 401 that asks for `X-API-Key`, or 404 `not-found` | The request reached a 1.1 instance, or the path is wrong |
| 404 `link-not-found` or `key-not-found` | Check the spelling and the case. For a key, send its name |
| 400 | `errors` names the field. Usually the reason is missing, or the JSON is not valid |
| 200, but the link still redirects | A 1.1 instance is still running, or this is another link |

**Last resort.** If the operator API cannot be used but the database can, this blocks a link on every 1.2 instance
as soon as it is committed. For a key, use `UPDATE api_keys` and `name = '<keyName>'` instead.

```sql
UPDATE links SET blocked_at = now() WHERE code = '<code>' AND blocked_at IS NULL;
```

It leaves no record. Block the target again through the API later, so that it has one.

### A block was a mistake

1. Look the link up, as in step 3 above. `linkBlocked` and `keyBlocked` show which blocks to remove. To see the
   records of a key block, look up the key:

   ```sh
   curl -s "$SERVICE/api/v1/operator/keys?name=<keyName>" -H "X-Operator-Key: $OPERATOR_KEY"
   ```

2. Remove the block, with a reason. For a key, send `name` instead of `code` to `/api/v1/operator/keys/unblock`:

   ```sh
   curl -i "$SERVICE/api/v1/operator/links/unblock" \
     -H "X-Operator-Key: $OPERATOR_KEY" -H 'Content-Type: application/json' \
     -d '{"code": "<code>", "reason": "Report 4711 was about another link"}'
   ```

3. Check the `status` in the response. After unblocking a key, look up one of its links instead.

   | Status | Meaning |
   |---|---|
   | `active` | The link redirects again. A link with idle expiry has a full new idle period |
   | `blocked` | The other block is still in force. Remove it too if it is also a mistake |
   | `expired` | Its `expiresAt` has passed, also if that was during the block, or it had idled out before the block. The owner must create a new link |
   | `deleted` | The owner deleted it |

4. If you blocked the wrong link or key, [block the right one](#a-harmful-link-is-reported) now.

Clicks and visits that the link missed while it was blocked are lost.

### Unblocking a key fails or takes long

Unblocking a key restarts the idle period of each of its links with idle expiry, in one transaction. It takes
longer the more such links the key has and, to a lesser degree, the more links the whole database has. Blocking a
key takes one small update, however many links it has.

**Signs:** the answer is 503 after `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` (60 s), or your client or proxy gives up
earlier. In the second case the unblock goes on in the background.

1. Look the key up. If `blocked` is true, the unblock is still running or was undone completely. In both cases
   its links are still stopped.
2. Check whether it is still running with the query in
   [The database is slow](#the-database-is-slow-or-the-pool-is-exhausted). It shows as
   `UPDATE links SET last_visited_at = GREATEST…`. If so, wait.
3. Otherwise raise `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` on one instance, for example to `10m`, restart it, and
   send the unblock directly to it, with a longer client timeout too.
4. If it fails before the limit, one of its statements may have exceeded `SHORTENER_DB_SOCKET_TIMEOUT` (10 s).
   Check why the database is slow, or raise that setting on the same instance.

**While it runs:**

- **Other visitors can get 503.** The many database writes can slow redirects of other keys' links too. In load tests on a
  busy laptop, some of them got 503 while a key with one million idle links was being unblocked. Unblock very large keys at
  a quiet time, and watch the 503s.
- **Do not start or restart instances.** The one that runs the unblock would abort it, because shutdown waits at
  most 35 seconds. One that starts has to wait for the same key and can exit with a database timeout.
- Other actions on this key or its links with idle expiry can get 503, and so can their owner when deleting such a
  link. The key can still create links.

### The service does not start

Read the last lines of the log.

| Log says | Do this |
|---|---|
| `… must be set`, `must be positive` or similar | Fix the named setting |
| `idle-expiry.grace-period …` | Set `SHORTENER_IDLE_EXPIRY_GRACE_PERIOD` from `1m` to `30d`, with a unit. A bare `600` means 600 milliseconds |
| `operator.unblock-timeout …` | Set `SHORTENER_OPERATOR_UNBLOCK_TIMEOUT` to at least `1s`, with a unit. A bare `60` means 60 milliseconds |
| `lock timeout`, during migration V7 | A long query, open transaction or backup is using `links` or `api_keys`. Let it finish or end it, then start again. See [Upgrading](#upgrading-from-11-to-12) |
| `lock timeout`, during migration V6 | The same, for `links` or `idempotency_keys`. See [Upgrading](#upgrading-from-10-to-11) |
| A read timeout during migration V5 | The `links` table is large. See [Upgrading](#upgrading-from-10-to-11) before you try again |
| `SHORTENER_API_KEYS is invalid: …` or `SHORTENER_OPERATOR_KEYS is invalid: …` | Fix the entry. The message gives its position or name, never the key |
| `… the key named X is also an API key` | Generate a new key for the operator X. An API key counts even if it is revoked, because it is still in the database |
| A query timeout or cancelled statement, after the migrations | Another instance may be [unblocking a key](#unblocking-a-key-fails-or-takes-long). Wait until it has finished, then start again |
| `SHORTENER_TRUSTED_PROXIES has an invalid address or range` | Use addresses or CIDR ranges, not host names |
| A connection or authentication error | Check the database, its URL and its credentials, then start the service again |
| A Flyway error | See [Migrations](#migrations). Do not edit applied scripts or the history table to get past it |

### The database is down

**Signs:** readiness fails while liveness is fine. Redirects and requests with an API key or a valid operator key
get 503. The log repeats `The database is unavailable or too slow`.

**Impact:** all short links are down. Queued clicks are lost within seconds, because each batch is
dropped after 3 attempts. Few are added meanwhile, because redirects fail as well. Visits to links with
idle expiry are kept and stored once the database is back.

1. Restore the database. Check its disk space, connection count and network.
2. **Do not restart the service.** It reconnects by itself, cannot start without the database, and would
   lose the waiting visits.
3. Confirm that readiness is 200 and a known link redirects.
4. Note the increase in `shortener_clicks_dropped_total{reason="insert_failed"}` as the loss.
5. If the outage lasted about as long as the grace period or longer, some links in use may have expired.
   See [Visits are not stored](#visits-are-not-stored), from step 4.

### The database is slow or the pool is exhausted

**Signs:** some requests get 503, `hikaricp_connections_pending` is above 0, and readiness may flap.

1. Find the long-running queries:

   ```sql
   SELECT pid, state, wait_event_type, now() - xact_start AS running, left(query, 80) AS query
   FROM pg_stat_activity
   WHERE application_name = 'url-shortener' AND state <> 'idle'
   ORDER BY xact_start;
   ```

2. **Statistics queries on `click_events`:** run `VACUUM ANALYZE click_events;`, and lower
   `SHORTENER_STATS_MAX_CONCURRENT` if they keep crowding out redirects.
3. **Waiting for locks:** look for manual sessions or migrations that hold them. To end one, use
   `SELECT pg_terminate_backend(<pid>);`. An `UPDATE links SET last_visited_at = GREATEST…` belongs to
   [unblocking a key](#unblocking-a-key-fails-or-takes-long). Ending it is safe, but the key stays blocked.
4. **Queries are fast but connections run out:** raise `SHORTENER_DB_POOL_SIZE`, within
   [PostgreSQL's limit](#database-connections-and-size).

### Clicks are dropped

Redirects still work; only statistics are affected. Look at the `reason`:

- **`queue_full`:** clicks arrive faster than they are written.
  1. Check whether the database is slow, and fix that first.
  2. For short bursts, raise `SHORTENER_CLICK_QUEUE_CAPACITY`. This uses more memory, and more clicks
     are at risk in a crash.
  3. For lasting load, add instances, or try a larger `SHORTENER_CLICK_BATCH_SIZE`.
- **`insert_failed`:** the log line ends with the type of error. A connection or timeout error means the
  database was unavailable or slow. For any other error, check the PostgreSQL log and disk space. One
  bad row makes its whole batch fail.
- **`shutdown`:** the database was too slow while the service stopped. Fix that, or raise
  `SHORTENER_CLICK_DRAIN_LIMIT` together with Spring's limit and the container's stop timeout, as in the
  [checklist](#deployment-checklist).

### The click writer has stopped

**Signs:** the queue depth rises and `shortener_clicks_written_total` stays flat, although the database
is healthy. An out-of-memory error can end the writer thread, for example.

1. Take a thread dump if you can, and look for a thread named `click-writer`:
   `docker compose kill -s QUIT shortener`, then read the log. This does not stop the service.
2. Restart the instance. If the thread has ended, the queued clicks are lost.
3. Check the memory limit and heap metrics.

### Visits are not stored

**Signs:** `shortener_visits_oldest_age_seconds` keeps rising. Usually the log has
`Could not store visits, will keep trying`, but not if a lock on the link is the cause.

**Impact:** none until the age nears the grace period. From then on, links in use expire and answer 410.

1. Check whether the database is [down](#the-database-is-down) or
   [slow](#the-database-is-slow-or-the-pool-is-exhausted), and fix that first. Look for sessions that hold
   locks on `links`.
2. If the database is healthy, take a thread dump as described above and look for a thread named
   `visit-writer`.
3. **Do not restart while the writer is only failing**, because shutdown loses visits that still cannot be
   stored. Restart if the thread has ended. Its waiting visits are then lost.
4. Afterwards, check for links that expired although they were in use:

   ```sql
   SELECT l.code, l.last_visited_at, max(c.clicked_at) AS latest_click
   FROM links l JOIN click_events c ON c.link_id = l.id
   WHERE l.idle_expiry_days IS NOT NULL AND l.deleted_at IS NULL
   GROUP BY l.id
   HAVING max(c.clicked_at) > COALESCE(l.last_visited_at, l.created_at) + interval '10 seconds';
   ```

   This reads many rows on a large database. It lists links with a click that was not stored as a visit,
   whether or not they have expired.
5. To bring them back, [restore the visits from the clicks](#restoring-visits-from-clicks). If the clicks
   are missing too, [raise the grace period](#choosing-the-grace-period) until the links have been visited.

### An instance crashed or was killed

At most a full queue of clicks was lost, normally about one second's worth. The last scraped
`shortener_click_queue_depth` gives a rough figure. Unstored visits to links with idle expiry are lost as
well, normally also about a second's worth; `shortener_visits_waiting` shows for how many links. The next
visit makes up for it. Links are safe, because creates are committed before they are confirmed. Clients can safely retry a create that had an `Idempotency-Key`.

If instances are killed during deployments, the stop timeout is probably below 75 seconds.

### Statistics or creates get 503 but the database is healthy

Too many are running at once. In this case the log has **no**
`The database is unavailable or too slow` line for the request.

- **Statistics:** one key may run 2 at a time and an instance 4. Others wait 1 second, then get 503. Ask
  the client to send fewer in parallel, or raise the limits together with the pool size. If the line
  **is** in the log, the query was too slow: ask for a shorter period, run `VACUUM ANALYZE click_events;`
  or raise `SHORTENER_STATS_QUERY_TIMEOUT`. Keep that below `SHORTENER_DB_SOCKET_TIMEOUT`.
- **Creates:** an instance runs 10 at a time, and others wait up to 5 seconds. Many simultaneous creates
  for the same key and URL wait for each other.
- **Creates without an alias time out repeatedly:** a long run of upcoming codes may be taken by aliases.
  Each attempt gets past some of them, so retries succeed in the end. To skip ahead at once, move the
  sequence as in step 3 of [Restore](#restore).

### Visitors get 429

- **Many unrelated visitors:** the service probably sees only the proxy's address.
  1. Check that `SHORTENER_TRUSTED_PROXIES` covers **every** proxy between the visitor and the service.
  2. Check that the proxy sends plain addresses in `X-Forwarded-For`. If an entry the service needs is
     not a plain address, for example because it includes a port, the proxy's own address is used.
- **One office or mobile network:** many people share an address. Raise `SHORTENER_REDIRECT_LIMIT`.
- **One API client:** it should respect `Retry-After`. Otherwise raise `SHORTENER_API_KEY_LIMIT`, which
  applies to all keys.

### Clients get 401 after a deployment

The API key list changed. Find `Provisioned N API keys and revoked M` in the log.

1. Correct `SHORTENER_API_KEYS` so that it has **all** the names and current keys.
2. Restart one instance. The change then applies to all of them, and names get their links back.
3. Make sure every instance has the same list. Otherwise, whichever starts last decides.

### An API key has leaked

1. Put a new key under the **same name** and restart. The old key stops working as soon as the first
   instance has started, and the name keeps its links.
2. Before restarting other instances, give them the new list too. One with the old list would bring the
   leaked key back.
3. Search the logs for that `apiKeyName` to find links that were created or deleted. Reads are not logged.
   Replacing the key does not stop the links that were created with it, so
   [block the harmful ones](#a-harmful-link-is-reported). If there are too many, block the key by its name. This
   also stops the owner's good links, and those created with the new key, until you unblock it.
4. The API cannot restore deleted links. In the database, `UPDATE links SET deleted_at = NULL WHERE code = '<code>';`
   does.

### An operator key has leaked

Whoever has it can block every link and unblock harmful ones.

1. Put a new key under the same name, or remove the entry, on **every** instance and restart them all. The old
   key works on each instance until that instance has restarted.
2. Search the logs for that `operatorName`, and look up each link and key that it changed. The records show the
   reasons.
3. Undo what was not legitimate: [unblock](#a-block-was-a-mistake), or [block again](#a-harmful-link-is-reported).
4. Check that the proxy restricts the [operator paths](#deployment-checklist).

### The visitor-hash salt leaked or changed

With the salt and a copy of the database, someone could test guesses of visitors' addresses against the
stored hashes. Set a new salt and restart. Visitors from before the change then count as new, so
`uniqueVisitors` is too high for periods that span it. Other figures are unaffected.

If the salt was changed by accident, restore the old one. Only the clicks in between are affected.

### Someone is guessing codes or keys

- **Codes:** many `not_found` redirects. The limit per address slows this down, but codes are sequential
  and public by design. Block the source at the proxy.
- **API keys:** many 401s. The service **does not limit** these, and each key of 32 or more characters
  costs a database query. Guessing a random key is not realistic, but the load can be a problem. Limit
  `/api/` by address at the proxy.
- **Operator keys:** also 401s without a limit, but they cost no database query. If they come from the internet,
  the proxy does not restrict the [operator paths](#deployment-checklist).

### The disk is filling up

`click_events` is almost certainly the largest table:

```sql
SELECT relname, pg_size_pretty(pg_total_relation_size(relid)) AS size
FROM pg_statio_user_tables ORDER BY pg_total_relation_size(relid) DESC;
```

1. Add disk space. This is the only fix that loses nothing.
2. Otherwise, agree how long clicks must be kept, back up, and delete older ones in small batches. This
   removes them from statistics for good. Repeat until no rows are deleted:

   ```sql
   DELETE FROM click_events WHERE id IN (
     SELECT id FROM click_events WHERE clicked_at < '<date>' ORDER BY id LIMIT 10000);
   ```

3. Run `VACUUM ANALYZE click_events;`. The freed space is reused for new clicks, but the files usually
   do not shrink.

Do not delete rows from `links`. Their codes could then be given out again.
