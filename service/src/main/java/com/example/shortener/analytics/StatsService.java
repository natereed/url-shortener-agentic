package com.example.shortener.analytics;

import com.example.shortener.analytics.LinkStats.DailyClicks;
import com.example.shortener.analytics.LinkStats.ReferrerClicks;
import com.example.shortener.analytics.StatsRepository.HostClicks;
import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.Link;
import com.example.shortener.links.LinkService;
import com.example.shortener.links.Owner;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class StatsService {

    private static final int MAX_REFERRERS = 10;

    private final LinkService links;
    private final StatsRepository repository;
    private final StatsPermits permits;
    private final Clock clock;
    private final TransactionTemplate snapshot;

    StatsService(LinkService links, StatsRepository repository, StatsPermits permits, Clock clock,
            PlatformTransactionManager transactionManager, ShortenerProperties properties) {
        this.links = links;
        this.repository = repository;
        this.permits = permits;
        this.clock = clock;
        // One snapshot for all queries, so that the figures agree with each other.
        this.snapshot = new TransactionTemplate(transactionManager);
        this.snapshot.setReadOnly(true);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        // This also replaces the shorter query timeout that applies outside transactions with a timeout.
        this.snapshot.setTimeout((int) properties.stats().queryTimeout().toSeconds());
    }

    /**
     * Returns the statistics of an owner's link in any state.
     *
     * @param from the first day as sent by the client, or null
     * @param to the last day as sent by the client, or null
     */
    public LinkStats get(Owner owner, String code, String from, String to) {
        // Checked before the link is looked up, so that the error does not reveal whether the code exists.
        StatsPeriod period = StatsPeriod.parse(from, to, LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC));
        return permits.run(owner.id(), () -> snapshot.execute(status -> {
            Link link = links.get(owner, code);
            repository.tuneTransaction();
            return assemble(link.code(), period,
                    repository.clicksPerDay(link.id(), period),
                    repository.clicksPerHost(link.id(), period, MAX_REFERRERS),
                    repository.uniqueVisitors(link.id(), period));
        }));
    }

    private static LinkStats assemble(String code, StatsPeriod period, List<Long> perDay,
            List<HostClicks> perHost, long uniqueVisitors) {
        List<DailyClicks> days = IntStream.range(0, perDay.size())
                .mapToObj(day -> new DailyClicks(period.from().plusDays(day), perDay.get(day)))
                .toList();
        List<ReferrerClicks> referrers = perHost.stream()
                .filter(entry -> entry.host() != null)
                .map(entry -> new ReferrerClicks(entry.host(), entry.clicks()))
                .toList();
        long direct = perHost.stream().filter(entry -> entry.host() == null).mapToLong(HostClicks::clicks).sum();
        long total = days.stream().mapToLong(DailyClicks::clicks).sum();
        return new LinkStats(code, period.from(), period.to(), total, uniqueVisitors, days, referrers, direct);
    }
}
