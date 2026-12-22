package com.example.shortener.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.links.LinkException;
import java.sql.SQLException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;

class ProblemsTest {

    @Test
    @DisplayName("NFR-4, M-61: an unexpected failure is a 500 that reveals nothing")
    void hidesInternals() {
        Problem problem = Problems.from(
                new BadSqlGrammarException("task", "SELECT secret FROM links", new SQLException("bad", "42601")));
        assertThat(problem.type()).isEqualTo(ProblemType.INTERNAL_ERROR);
        assertThat(problem.json(500, "/x")).doesNotContain("SELECT", "Exception", "bad");
    }

    @Test
    @DisplayName("NFR-16: database outages and timeouts are 503 with Retry-After")
    void mapsDatabaseFailures() {
        for (Exception failure : new Exception[] {
            new CannotCreateTransactionException("x"), new TransactionTimedOutException("x"),
            new QueryTimeoutException("x"), new LinkException(LinkException.Reason.BUSY),
            new UncategorizedSQLException("x", null, new SQLException("cancelled", "57014"))}) {
            Problem problem = Problems.from(failure);
            assertThat(problem.type()).isEqualTo(ProblemType.SERVICE_UNAVAILABLE);
            assertThat(problem.headers()).containsKey("Retry-After");
        }
    }
}
