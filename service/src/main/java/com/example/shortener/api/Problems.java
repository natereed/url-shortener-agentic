package com.example.shortener.api;

import com.example.shortener.links.InvalidRequestException;
import com.example.shortener.links.LinkException;
import java.sql.SQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.ErrorResponse;

/** Chooses the problem response for an exception, and logs those that are not the client's doing. */
public final class Problems {

    private static final Logger log = LoggerFactory.getLogger(Problems.class);

    private Problems() {
    }

    public static Problem from(Exception exception) {
        return switch (exception) {
            case InvalidRequestException e -> Problem.invalid(e.errors());
            case LinkException e -> Problem.of(typeOf(e.reason()));
            case HttpMessageNotReadableException _ ->
                    Problem.of(ProblemType.MALFORMED_REQUEST, "The request body is not valid JSON.");
            case RequestRejectedException _ -> Problem.of(ProblemType.MALFORMED_REQUEST);
            case ErrorResponse e when e.getStatusCode().is4xxClientError() -> fromFramework(e);
            default -> fromFailure(exception);
        };
    }

    private static ProblemType typeOf(LinkException.Reason reason) {
        return switch (reason) {
            case NOT_FOUND -> ProblemType.LINK_NOT_FOUND;
            case KEY_NOT_FOUND -> ProblemType.KEY_NOT_FOUND;
            case GONE -> ProblemType.LINK_GONE;
            case ALIAS_TAKEN -> ProblemType.ALIAS_TAKEN;
            case IDEMPOTENCY_IN_PROGRESS -> ProblemType.IDEMPOTENCY_IN_PROGRESS;
            case IDEMPOTENCY_KEY_REUSED -> ProblemType.IDEMPOTENCY_KEY_REUSED;
            case BUSY -> ProblemType.SERVICE_UNAVAILABLE;
        };
    }

    private static Problem fromFramework(ErrorResponse error) {
        Problem problem = Problem.of(ProblemType.forStatus(error.getStatusCode().value()));
        String allow = error.getHeaders().getFirst(HttpHeaders.ALLOW);
        return allow == null ? problem : problem.withHeader(HttpHeaders.ALLOW, allow);
    }

    private static Problem fromFailure(Exception exception) {
        if (isDatabaseUnavailable(exception)) {
            log.warn("The database is unavailable or too slow: {}", exception.getClass().getSimpleName());
            return Problem.of(ProblemType.SERVICE_UNAVAILABLE);
        }
        log.error("Unexpected error", exception);
        return Problem.of(ProblemType.INTERNAL_ERROR);
    }

    private static boolean isDatabaseUnavailable(Exception exception) {
        if (exception instanceof CannotCreateTransactionException
                || exception instanceof TransactionTimedOutException
                || exception instanceof DataAccessResourceFailureException
                || exception instanceof TransientDataAccessException
                || exception instanceof RecoverableDataAccessException) {
            return true;
        }
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            // Connection, resource, cancelled-query or shutdown, system and lock-timeout errors.
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("(08|53|57|58).*|55P03")) {
                return true;
            }
        }
        return false;
    }
}
