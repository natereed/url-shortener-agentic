package com.example.shortener.links;

import com.example.shortener.codes.AliasPolicy;
import com.example.shortener.codes.CodeSequence;
import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.CreateLinkCommand.NumberValue;
import com.example.shortener.links.CreateLinkCommand.Value;
import com.example.shortener.links.IdempotencyRepository.StoredResponse;
import com.example.shortener.links.InvalidRequestException.FieldError;
import com.example.shortener.links.LinkException.Reason;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** The life cycle of links. Every link must be created here, because the duplicate rule lives here. */
@Service
public class LinkService {

    private static final Logger log = LoggerFactory.getLogger(LinkService.class);

    private static final int CREATED = 201;
    private static final int EXISTING = 200;

    private static final BigDecimal MIN_IDLE_DAYS = BigDecimal.ONE;
    private static final BigDecimal MAX_IDLE_DAYS = BigDecimal.valueOf(365);

    /** Stored with idempotent responses, so it must not change. */
    private static final int NO_IDLE_EXPIRY = 0;
    /** Never stored, so it equals no stored value. */
    private static final int INVALID_IDLE_EXPIRY = -1;

    /** RFC 3339 with a four-digit year, so that every accepted time also fits the database. */
    private static final Pattern DATE_TIME = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}[Tt]\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?([Zz]|[+-]\\d{2}:\\d{2})");

    private final LinkRepository links;
    private final IdempotencyRepository idempotency;
    private final VisitTracker visits;
    private final CodeSequence codes;
    private final UrlPolicy urlPolicy;
    private final Clock clock;
    private final TransactionTemplate createTransaction;
    private final Semaphore createPermits;
    private final Duration createTimeout;
    private final Duration defaultExpiry;
    private final Duration idempotencyRetention;

    LinkService(LinkRepository links, IdempotencyRepository idempotency, VisitTracker visits,
            CodeSequence codes, UrlPolicy urlPolicy, Clock clock, PlatformTransactionManager transactionManager,
            ShortenerProperties properties) {
        this.links = links;
        this.idempotency = idempotency;
        this.visits = visits;
        this.codes = codes;
        this.urlPolicy = urlPolicy;
        this.clock = clock;
        this.createTimeout = properties.create().transactionTimeout();
        this.createPermits = new Semaphore(properties.create().maxConcurrent(), true);
        this.defaultExpiry = properties.defaultLinkExpiry();
        this.idempotencyRetention = properties.idempotencyRetention();
        this.createTransaction = new TransactionTemplate(transactionManager);
        this.createTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.createTransaction.setTimeout((int) createTimeout.toSeconds());
    }

    /** The response to a create request, exactly as it is stored for idempotent retries. */
    public record CreateResponse(int status, String body) {
    }

    /** @param submittedIdleDays {@link #NO_IDLE_EXPIRY} or {@link #INVALID_IDLE_EXPIRY} if there is no valid value */
    private record ValidRequest(String url, UrlPolicy.ValidUrl checkedUrl, String alias, Instant expiresAt,
            int submittedIdleDays) {

        Integer idleExpiryDays() {
            return submittedIdleDays == NO_IDLE_EXPIRY ? null : submittedIdleDays;
        }
    }

    private record Outcome(CreateResponse response, Link created) {
    }

    /**
     * Creates a link, or returns the owner's existing one for the same URL.
     *
     * @param idempotencyKey the client's key, or null
     * @param renderer turns the link into the response body, which is stored with the link
     */
    public CreateResponse create(Owner owner, CreateLinkCommand command, String idempotencyKey,
            Function<Link, String> renderer) {
        Instant now = now();
        List<FieldError> errors = new ArrayList<>();
        ValidRequest request = validate(command, now, errors);

        acquireCreatePermit();
        Outcome outcome;
        try {
            outcome = createTransaction.execute(
                    status -> createInTransaction(owner, command, idempotencyKey, renderer, now, errors, request));
        } finally {
            createPermits.release();
        }
        if (outcome.created() != null) {
            log.atInfo()
                    .addKeyValue("action", "link.create")
                    .addKeyValue("code", outcome.created().code())
                    .addKeyValue("apiKeyName", owner.name())
                    .addKeyValue("destinationHost", request.checkedUrl().host())
                    .log("Link created");
        }
        return outcome.response();
    }

    private Outcome createInTransaction(Owner owner, CreateLinkCommand command, String idempotencyKey,
            Function<Link, String> renderer, Instant now, List<FieldError> errors, ValidRequest request) {
        byte[] fingerprint = null;
        if (idempotencyKey != null) {
            // Always taken before the duplicate lock and never waited for, so the two cannot deadlock.
            if (!idempotency.tryLock(owner.id(), idempotencyKey)) {
                throw new LinkException(Reason.IDEMPOTENCY_IN_PROGRESS);
            }
            fingerprint = command.fingerprint();
            Optional<StoredResponse> stored = idempotency.find(owner.id(), idempotencyKey, now);
            if (stored.isPresent()) {
                Integer storedIdleDays = stored.get().idleExpiryDays();
                if (!Arrays.equals(stored.get().requestHash(), fingerprint)
                        || (storedIdleDays != null && storedIdleDays != request.submittedIdleDays())) {
                    throw new LinkException(Reason.IDEMPOTENCY_KEY_REUSED);
                }
                return new Outcome(new CreateResponse(stored.get().status(), stored.get().body()), null);
            }
        }
        // Only reported now, because a valid retry may arrive after its expiresAt has passed.
        if (!errors.isEmpty()) {
            throw new InvalidRequestException(errors);
        }

        byte[] urlHash = Hashes.sha256(request.checkedUrl().normalized());
        Link existing = null;
        Link created = null;
        if (request.alias() != null) {
            created = links.insert(owner.id(), request.alias(), true, request.url(), urlHash, now,
                            request.expiresAt(), request.idleExpiryDays())
                    .orElseThrow(() -> new LinkException(Reason.ALIAS_TAKEN));
        } else {
            links.lockDuplicates(owner.id(), urlHash);
            existing = links.findActiveDuplicate(owner.id(), urlHash, request.checkedUrl().fragment(), now)
                    .orElse(null);
            if (existing == null) {
                created = insertWithNextCode(owner, request, urlHash, now);
            }
        }

        CreateResponse response = created != null
                ? new CreateResponse(CREATED, renderer.apply(created))
                : new CreateResponse(EXISTING, renderer.apply(existing));
        if (idempotencyKey != null) {
            idempotency.save(owner.id(), idempotencyKey,
                    new StoredResponse(
                            fingerprint, request.submittedIdleDays(), response.status(), response.body()),
                    now.plus(idempotencyRetention));
        }
        return new Outcome(response, created);
    }

    /**
     * Skips codes that are taken by aliases. Only the transaction timeout limits this:
     * sequence values survive a rollback, so even a failed attempt moves past a long run.
     */
    private Link insertWithNextCode(Owner owner, ValidRequest request, byte[] urlHash, Instant now) {
        Optional<Link> link;
        do {
            link = links.insert(owner.id(), codes.next(), false, request.url(), urlHash, now,
                    request.expiresAt(), request.idleExpiryDays());
        } while (link.isEmpty());
        return link.get();
    }

    /** Finds a link of any owner that a visitor asked for, with its state at the given time. */
    public Optional<Link> findForRedirect(String code, Instant now) {
        return AliasPolicy.isCode(code) ? links.findByCode(code, now) : Optional.empty();
    }

    /**
     * Restarts the idle period of a link that was just followed, if it has one. The visit is stored in
     * the background, so the visitor does not wait for it.
     */
    public void recordVisit(Link link, Instant visitedAt) {
        if (link.idleExpiryDays() != null) {
            visits.record(link.id(), visitedAt.truncatedTo(ChronoUnit.MICROS));
        }
    }

    /** Finds an owner's link in any state. Another owner's link is reported as not found. */
    public Link get(Owner owner, String code) {
        return Optional.of(code)
                .filter(AliasPolicy::isCode)
                .flatMap(c -> links.findOwned(owner.id(), c, now()))
                .orElseThrow(() -> new LinkException(Reason.NOT_FOUND));
    }

    public void delete(Owner owner, String code) {
        if (!AliasPolicy.isCode(code) || !links.softDelete(owner.id(), code, now())) {
            throw new LinkException(Reason.NOT_FOUND);
        }
        log.atInfo()
                .addKeyValue("action", "link.delete")
                .addKeyValue("code", code)
                .addKeyValue("apiKeyName", owner.name())
                .log("Link deleted");
    }

    /** The database keeps microseconds, so the create response must not show more than later reads. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private void acquireCreatePermit() {
        try {
            if (!createPermits.tryAcquire(createTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new LinkException(Reason.BUSY);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LinkException(Reason.BUSY);
        }
    }

    private ValidRequest validate(CreateLinkCommand command, Instant now, List<FieldError> errors) {
        UrlPolicy.ValidUrl url = null;
        if (command.url().isAbsent()) {
            errors.add(new FieldError("url", "is required"));
        } else if (isString(command.url(), "url", errors)) {
            try {
                url = urlPolicy.check(command.url().text());
            } catch (UrlPolicy.InvalidUrlException e) {
                errors.add(new FieldError("url", e.getMessage()));
            }
        }

        if (!command.alias().isAbsent() && isString(command.alias(), "alias", errors)) {
            AliasPolicy.violation(command.alias().text())
                    .ifPresent(message -> errors.add(new FieldError("alias", message)));
        }

        Instant expiresAt = defaultExpiry == null ? null : now.plus(defaultExpiry);
        if (!command.expiresAt().isAbsent() && isString(command.expiresAt(), "expiresAt", errors)) {
            expiresAt = parseExpiry(command.expiresAt().text(), now, errors);
        }
        return new ValidRequest(command.url().text(), url, command.alias().text(), expiresAt,
                idleExpiryDays(command.idleExpiryDays(), errors));
    }

    private static int idleExpiryDays(NumberValue value, List<FieldError> errors) {
        if (value.isAbsent()) {
            return NO_IDLE_EXPIRY;
        }
        BigDecimal days = value.number();
        // The range is checked first, because writing out a number such as 1e999999999 would use up the memory.
        if (value.wrongType() || days.compareTo(MIN_IDLE_DAYS) < 0 || days.compareTo(MAX_IDLE_DAYS) > 0
                || days.stripTrailingZeros().scale() > 0) {
            errors.add(new FieldError("idleExpiryDays", "must be a whole number from 1 to 365"));
            return INVALID_IDLE_EXPIRY;
        }
        return days.intValueExact();
    }

    private static boolean isString(Value value, String field, List<FieldError> errors) {
        if (value.wrongType()) {
            errors.add(new FieldError(field, "must be a string"));
        }
        return !value.wrongType();
    }

    private static Instant parseExpiry(String text, Instant now, List<FieldError> errors) {
        Instant expiry = null;
        if (DATE_TIME.matcher(text).matches()) {
            try {
                expiry = OffsetDateTime.parse(text.toUpperCase(Locale.ROOT)).toInstant()
                        .truncatedTo(ChronoUnit.MICROS);
            } catch (DateTimeParseException e) {
                // Reported below: the text has the right shape but is not a real date or time.
            }
        }
        if (expiry == null || expiry.atOffset(ZoneOffset.UTC).getYear() > 9999) {
            errors.add(new FieldError("expiresAt", "must be an ISO 8601 date and time with a UTC offset"));
            return null;
        }
        if (!expiry.isAfter(now)) {
            errors.add(new FieldError("expiresAt", "must be in the future"));
        }
        return expiry;
    }
}
