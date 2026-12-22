package com.example.shortener.analytics;

import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionOperations;

@Repository
class JdbcClickStore implements ClickStore {

    private static final String INSERT =
            "INSERT INTO click_events (link_id, clicked_at, referrer_host, visitor_hash) VALUES (?, ?, ?, ?)";

    private final JdbcTemplate jdbc;
    private final TransactionOperations transaction;

    JdbcClickStore(JdbcTemplate jdbc, TransactionOperations transaction) {
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    @Override
    public void insert(List<ClickEvent> clicks) {
        transaction.executeWithoutResult(status ->
                jdbc.batchUpdate(INSERT, clicks, clicks.size(), (statement, click) -> {
                    statement.setLong(1, click.linkId());
                    statement.setObject(2, click.clickedAt().atOffset(ZoneOffset.UTC));
                    statement.setString(3, click.referrerHost());
                    statement.setLong(4, click.visitorHash());
                }));
    }
}
