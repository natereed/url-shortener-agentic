# Operating the URL shortener

For whoever deploys the service or is on call for it. Settings are described in the
[README](README.md#configuration); values below are the defaults.

**On call?** Go to the [runbook](#runbook).

**Contents:** [Deployment checklist](#deployment-checklist) · [Health](#health-and-readiness) ·
[Metrics and alerts](#metrics-and-alerts) · [Logs](#logs) · [Backups](#backups) ·
[Migrations](#migrations) · [Scaling limits](#scaling-limits) · [Runbook](#runbook)

## What to know first

- **Everything needs PostgreSQL.** There is no cache, so without the database even redirects fail (503).
- **Clicks wait in memory.** A crash loses the clicks that are not written yet.
- **Rate limits are in memory** too. They are per instance and reset at restart.
- **Nothing is ever cleaned up** except expired idempotency records, once an hour. Links and clicks
  only grow.

## Deployment checklist

- [ ] Set `SHORTENER_TRUSTED_PROXIES` to your proxy's addresses. Without it, all visitors share one rate limit.
- [ ] Block `/actuator/` and `/v3/` from the internet at the proxy. They are public and not rate-limited.
- [ ] Terminate TLS at the proxy. The service is configured for plain HTTP only.
- [ ] Allow at least **75 seconds** to stop. Shutdown takes up to 35 s for running requests, then up to
      30 s (`SHORTENER_CLICK_DRAIN_LIMIT`) for queued clicks. If you raise that limit, raise this too.
- [ ] Set a restart policy. The process exits if the database is unreachable at startup, and
      `compose.yaml` has no restart policy.
- [ ] Set a container memory limit. The JVM heap may use 75% of it.
- [ ] Store the visitor-hash salt and API keys in a secret store. Neither can be recovered from the database.
- [ ] Set up backups. The repository has none.

## Health and readiness

| Endpoint | Checks | Use it for |
|---|---|---|
| `/actuator/health/liveness` | Only the process itself | Deciding when to restart |
| `/actuator/health/readiness` | Accepting traffic, and the database | Deciding when to send traffic |
| `/actuator/health` | Everything, including the database | Looking by hand |

Each answers 200 when healthy and 503 when not, without details.

- **Do not use `/actuator/health` for liveness.** A database outage would restart every instance,
  which does not help and loses queued clicks.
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
| `shortener_redirects_total{outcome}` | Redirect requests: `redirected`, `not_found` or `gone`. Includes `HEAD`, which records no click |
| `shortener_rate_limited_total{limiter}` | Requests refused with 429: `api_key` or `redirect` |
| `http_server_requests_seconds_*` | Requests by status and route: count, total time and maximum |
| `hikaricp_connections_*` | Connection pool: active, idle, pending and so on |
| `jvm_*` | Memory, garbage collection and threads |

### Suggested alerts

The thresholds are starting points, not measured values. Adjust them to your traffic.

| Alert | Expression | Go to |
|---|---|---|
| **Clicks dropped** | `sum by (reason) (increase(shortener_clicks_dropped_total[5m])) > 0` | [Clicks dropped](#clicks-are-dropped) |
| **Queue filling** | `shortener_click_queue_depth > 5000` for 1 min | [Clicks dropped](#clicks-are-dropped) |
| **Writer stopped** | `shortener_click_queue_depth > 0 and rate(shortener_clicks_written_total[5m]) == 0` for 5 min | [Writer stopped](#the-click-writer-has-stopped) |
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
| `Provisioned N API keys and revoked M` | Startup. Check M after changing keys |
| `SHORTENER_API_KEYS is empty, so API keys are unchanged` | Startup. Harmless only if intended |
| `Deleted N expired idempotency records` | Hourly cleanup |
| `Could not delete expired idempotency records after deleting N: …` | Cleanup failed. It runs again an hour later |
| `The database is unavailable or too slow: …` | A request got 503 because of the database |
| `Dropped N clicks after 3 failed inserts: …` | Clicks lost, `insert_failed` |
| `Dropped N clicks that were not written within the shutdown limit` | Clicks lost, `shutdown` |
| `Could not record a click: …` | One click lost. The redirect still worked |
| `Unexpected error` | A request got 500. Has a stack trace. Please report it as a bug |

Dropping clicks because the queue is full is **not** logged, only counted.

The service is written to keep API keys, full URLs, IP addresses, user agents and full referrers out
of its logs. For this reason `application.yaml` holds two Tomcat loggers at `WARN`. Do not lower them
in production, because they can quote API keys.

## Backups

All lasting state is in PostgreSQL. Back up the whole database, including the `link_code_seq` sequence
and Flyway's `flyway_schema_history` table. Store two secrets separately, because the backup does not
contain them: the visitor-hash salt, and the API keys (only their hashes are in the database).

With managed PostgreSQL, prefer its continuous backups with point-in-time recovery. For the Compose
setup:

```sh
docker compose exec -T postgres pg_dump -U shortener -d shortener -Fc > shortener.dump
```

### Restore

> A restore from an older backup forgets the links created since. Without step 3, their codes will be
> **given to new links**, so short URLs already in circulation would lead to someone else's destination.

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
5. Start the service with the **original salt** and the intended `SHORTENER_API_KEYS`. The restore also
   brought back old key hashes and revoked keys; a non-empty list corrects them at startup.
6. Check readiness, then follow a known link.

Practise this on a copy before you need it.

## Migrations

Flyway applies the scripts in `src/main/resources/db/migration` at startup, before the service accepts
requests. If one fails, the process exits.

| Version | Creates |
|---|---|
| V1 | `api_keys` |
| V2 | `links` and the `link_code_seq` sequence |
| V3 | `idempotency_keys` |
| V4 | `click_events` and its statistics index |

- **There are no down migrations.** To go back, restore a backup or write a new migration. Back up first.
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

The load test (`mvn test -Pload`) requires 500 redirects per second with all clicks stored within
5 seconds. Anything above that is untested.

### Database connections and size

- Each instance opens up to 20 connections. PostgreSQL allows 100 by default and reserves a few, so
  **four instances** is the most at default settings.
- Creates can hold 10 connections and statistics 4, which leaves 6 of the 20 for redirects, logins and
  clicks. If you raise those limits, raise the pool size as well.
- `click_events` grows by one row per click, forever. Statistics slow down with the number of clicks on
  the link in the period. The load test covers one million clicks on one link.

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

## Runbook

The architecture document was not available when this was written, so these failure modes come from the
code. Compare the list with the architecture's before relying on it as complete.

The commands are for the Compose setup. Open a database prompt with
`docker compose exec postgres psql -U shortener -d shortener`.

### The service does not start

Read the last lines of the log.

| Log says | Do this |
|---|---|
| `… must be set`, `must be positive` or similar | Fix the named setting |
| `SHORTENER_API_KEYS is invalid: …` | Fix the entry. The message gives its position or name, never the key |
| `SHORTENER_TRUSTED_PROXIES has an invalid address or range` | Use addresses or CIDR ranges, not host names |
| A connection or authentication error | Check the database, its URL and its credentials, then start the service again |
| A Flyway error | See [Migrations](#migrations). Do not edit applied scripts or the history table to get past it |

### The database is down

**Signs:** readiness fails while liveness is fine. Redirects and requests with an API key get 503. The
log repeats `The database is unavailable or too slow`.

**Impact:** all short links are down. Queued clicks are lost within seconds, because each batch is
dropped after 3 attempts. Few are added meanwhile, because redirects fail as well.

1. Restore the database. Check its disk space, connection count and network.
2. **Do not restart the service.** It reconnects by itself, and cannot start without the database.
3. Confirm that readiness is 200 and a known link redirects.
4. Note the increase in `shortener_clicks_dropped_total{reason="insert_failed"}` as the loss.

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
   `SELECT pg_terminate_backend(<pid>);`.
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
  `SHORTENER_CLICK_DRAIN_LIMIT` together with the container's stop timeout.

### The click writer has stopped

**Signs:** the queue depth rises and `shortener_clicks_written_total` stays flat, although the database
is healthy. An out-of-memory error can end the writer thread, for example.

1. Take a thread dump if you can, and look for a thread named `click-writer`:
   `docker compose kill -s QUIT shortener`, then read the log. This does not stop the service.
2. Restart the instance. If the thread has ended, the queued clicks are lost.
3. Check the memory limit and heap metrics.

### An instance crashed or was killed

At most a full queue of clicks was lost, normally about one second's worth. The last scraped
`shortener_click_queue_depth` gives a rough figure. Links are safe, because creates are committed before
they are confirmed. Clients can safely retry a create that had an `Idempotency-Key`.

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
4. The API cannot restore deleted links. In the database, `UPDATE links SET deleted_at = NULL WHERE code = '<code>';`
   does.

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
