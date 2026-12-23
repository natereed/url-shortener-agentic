package com.example.shortener.links;

import com.example.shortener.config.ShortenerProperties;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
class JdbcVisitStore implements VisitStore {

    /**
     * A visit is only stored if its link will still be active this much later. Otherwise a create could
     * find the link expired and make a new one, just before this transaction commits and revives the
     * old one. So this must be longer than the transaction may take.
     */
    static final Duration MARGIN = Duration.ofSeconds(5);
    private static final int TRANSACTION_SECONDS = 2;

    /**
     * Skips links that another transaction holds, so that they delay no others and instances cannot
     * deadlock. This lock does not conflict with inserting clicks.
     */
    private static final String LOCK = "SELECT id, " + LinkState.SQL
            + " AS state FROM links WHERE id IN (:ids) FOR NO KEY UPDATE SKIP LOCKED";

    /** Another instance may already have stored a later visit. */
    private static final String UPDATE =
            "UPDATE links SET last_visited_at = ? WHERE id = ? AND COALESCE(last_visited_at, created_at) < ?";

    private final JdbcClient jdbc;
    private final JdbcTemplate batches;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final Duration gracePeriod;

    JdbcVisitStore(JdbcClient jdbc, JdbcTemplate batches, PlatformTransactionManager transactionManager, Clock clock,
            ShortenerProperties properties) {
        this.jdbc = jdbc;
        this.batches = batches;
        this.clock = clock;
        this.gracePeriod = properties.idleExpiry().gracePeriod();
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(TRANSACTION_SECONDS);
    }

    @Override
    public Result store(List<Visit> visits) {
        return transaction.execute(status -> {
            Map<Long, LinkState> states = lock(visits);
            List<Visit> storable = visits.stream()
                    .filter(visit -> states.get(visit.linkId()) == LinkState.ACTIVE).toList();
            return new Result(states.keySet(), update(storable), states.size() - storable.size());
        });
    }

    /**
     * Locks the links that are free, and returns the state that each will have after the margin. Takes the
     * time inside the transaction, so that waiting for a connection does not use up the margin.
     */
    private Map<Long, LinkState> lock(List<Visit> visits) {
        Map<Long, LinkState> states = new HashMap<>();
        jdbc.sql(LOCK)
                .param("ids", visits.stream().map(Visit::linkId).toList())
                .params(LinkState.at(clock.instant().plus(MARGIN), gracePeriod))
                .query(rs -> {
                    states.put(rs.getLong("id"), LinkState.valueOf(rs.getString("state")));
                });
        return states;
    }

    private int update(List<Visit> visits) {
        if (visits.isEmpty()) {
            return 0;
        }
        int[][] updated = batches.batchUpdate(UPDATE, visits, visits.size(), (statement, visit) -> {
            statement.setObject(1, LinkRepository.utc(visit.visitedAt()));
            statement.setLong(2, visit.linkId());
            statement.setObject(3, LinkRepository.utc(visit.visitedAt()));
        });
        return Arrays.stream(updated).flatMapToInt(Arrays::stream).sum();
    }
}
