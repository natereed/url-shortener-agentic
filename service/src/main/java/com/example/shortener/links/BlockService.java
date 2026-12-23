package com.example.shortener.links;

import com.example.shortener.codes.AliasPolicy;
import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.BlockRecord.Action;
import com.example.shortener.links.BlockRepository.LockedTarget;
import com.example.shortener.links.BlockRepository.Target;
import com.example.shortener.links.InvalidRequestException.FieldError;
import com.example.shortener.links.LinkException.Reason;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lets operators block and unblock links and API keys. A block is in force on every instance once its
 * transaction has committed, because each redirect reads it from the database.
 */
@Service
public class BlockService {

    private static final Logger log = LoggerFactory.getLogger(BlockService.class);

    private static final int MAX_REASON_LENGTH = 500;

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    /** Shorter than the database's socket timeout, which would break the connection. */
    private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(4);
    /** Keeps each statement well within the database's socket timeout, however many links a key has. */
    private static final int IDS_PER_STATEMENT = 50_000;

    private final BlockRepository blocks;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final TransactionTemplate unblockKeyTransaction;

    BlockService(BlockRepository blocks, Clock clock, PlatformTransactionManager transactionManager,
            ShortenerProperties properties) {
        this.blocks = blocks;
        this.clock = clock;
        this.transaction = transaction(transactionManager, TIMEOUT);
        this.unblockKeyTransaction = transaction(transactionManager, properties.operator().unblockTimeout());
    }

    private static TransactionTemplate transaction(PlatformTransactionManager manager, Duration timeout) {
        TransactionTemplate template = new TransactionTemplate(manager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setTimeout((int) timeout.toSeconds());
        return template;
    }

    /** A string from an operator's request. The value is null if it is absent, and unused if it has the wrong type. */
    public record Text(String value, boolean wrongType) {
    }

    /** Validates, performs and records an action on a link, and returns what a lookup would then show. */
    public LinkBlocks changeLink(Operator operator, Action action, Text code, Text reason) {
        validate("code", code, reason);
        requireLink(AliasPolicy.isCode(code.value()));
        LinkBlocks result = transaction.execute(status -> {
            Instant now = change(Target.LINK, code.value(), operator, action, reason.value());
            return blocks.findLink(code.value(), now).orElseThrow();
        });
        logAction("link", action, "code", code.value(), operator, result.records().getFirst());
        return result;
    }

    /** Validates, performs and records an action on an API key, and returns what a lookup would then show. */
    public KeyBlocks changeKey(Operator operator, Action action, Text name, Text reason) {
        validate("name", name, reason);
        requireKey(Owner.isName(name.value()));
        KeyBlocks result = (action == Action.UNBLOCK ? unblockKeyTransaction : transaction).execute(status -> {
            change(Target.KEY, name.value(), operator, action, reason.value());
            return blocks.findKey(name.value()).orElseThrow();
        });
        logAction("key", action, "apiKeyName", name.value(), operator, result.records().getFirst());
        return result;
    }

    public LinkBlocks findLink(String code) {
        requirePresent("code", code);
        requireLink(AliasPolicy.isCode(code));
        return blocks.findLink(code, now()).orElseThrow(() -> new LinkException(Reason.NOT_FOUND));
    }

    public KeyBlocks findKey(String name) {
        requirePresent("name", name);
        requireKey(Owner.isName(name));
        return blocks.findKey(name).orElseThrow(() -> new LinkException(Reason.KEY_NOT_FOUND));
    }

    /** Changes the block, if the target is not already as wanted, and adds the record. Returns the action's time. */
    private Instant change(Target target, String identifier, Operator operator, Action action, String reason) {
        blocks.limitLockWaits(LOCK_TIMEOUT);
        LockedTarget locked = blocks.lock(target, identifier).orElseThrow(() ->
                new LinkException(target == Target.LINK ? Reason.NOT_FOUND : Reason.KEY_NOT_FOUND));
        Instant now = now();
        boolean changed = locked.blocked() != (action == Action.BLOCK);
        if (changed && action == Action.BLOCK) {
            blocks.setBlockedAt(target, locked.id(), now);
        } else if (changed) {
            restartIdlePeriods(target, locked.id(), now);
            blocks.setBlockedAt(target, locked.id(), null);
        }
        blocks.addRecord(target, locked.id(), new BlockRecord(action, operator.name(), reason, now, changed));
        return now;
    }

    /**
     * Also done if another block stays in force. Otherwise, once this block is gone, the link could seem
     * to have idled out between the beginnings of the two.
     */
    private void restartIdlePeriods(Target target, long id, Instant now) {
        if (target == Target.LINK) {
            blocks.restartIdlePeriod(id, now);
            return;
        }
        long last = blocks.highestLinkId();
        for (long first = 1; first <= last; first += IDS_PER_STATEMENT) {
            blocks.restartIdlePeriods(id, first, first + IDS_PER_STATEMENT - 1, now);
        }
    }

    /** The reason is left out, because it can contain URLs or personal data. */
    private static void logAction(String target, Action action, String identifier, String value, Operator operator,
            BlockRecord record) {
        log.atInfo()
                .addKeyValue("action", target + (action == Action.BLOCK ? ".block" : ".unblock"))
                .addKeyValue(identifier, value)
                .addKeyValue("operatorName", operator.name())
                .addKeyValue("changed", record.changed())
                .log(action == Action.BLOCK ? "Block confirmed" : "Unblock confirmed");
    }

    private static void validate(String targetField, Text target, Text reason) {
        List<FieldError> errors = new ArrayList<>();
        if (target.wrongType()) {
            errors.add(new FieldError(targetField, "must be a string"));
        } else if (isMissing(target.value())) {
            errors.add(new FieldError(targetField, "is required"));
        }
        reasonViolation(reason).ifPresent(message -> errors.add(new FieldError("reason", message)));
        if (!errors.isEmpty()) {
            throw new InvalidRequestException(errors);
        }
    }

    private static Optional<String> reasonViolation(Text reason) {
        if (reason.wrongType()) {
            return Optional.of("must be a string");
        }
        String value = reason.value();
        if (value == null || value.codePoints().allMatch(BlockService::isBlank)) {
            return Optional.of("is required");
        }
        if (value.indexOf('\0') >= 0) {
            return Optional.of("must not contain a null character");
        }
        // Characters as the database counts them, so an emoji is one.
        if (value.codePointCount(0, value.length()) > MAX_REASON_LENGTH) {
            return Optional.of("must be at most " + MAX_REASON_LENGTH + " characters");
        }
        return Optional.empty();
    }

    /** The same characters as \s in the contract's pattern, which includes no-break spaces. */
    private static boolean isBlank(int character) {
        return Character.isWhitespace(character) || Character.isSpaceChar(character) || character == 0xFEFF;
    }

    private static void requirePresent(String field, String value) {
        if (isMissing(value)) {
            throw new InvalidRequestException(List.of(new FieldError(field, "is required")));
        }
    }

    private static boolean isMissing(String value) {
        return value == null || value.isEmpty();
    }

    private static void requireLink(boolean possible) {
        if (!possible) {
            throw new LinkException(Reason.NOT_FOUND);
        }
    }

    private static void requireKey(boolean possible) {
        if (!possible) {
            throw new LinkException(Reason.KEY_NOT_FOUND);
        }
    }

    /** The database keeps microseconds, so the response must not show more than later reads. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
