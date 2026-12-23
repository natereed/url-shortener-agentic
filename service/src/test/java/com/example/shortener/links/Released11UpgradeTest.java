package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.OperatorTest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.utility.MountableFile;

/**
 * Starts the service on a database that version 1.1.0 created and filled, and runs the statements of
 * 1.1.0 beside it, as its instances do during an upgrade and after a rollback.
 */
class Released11UpgradeTest extends OperatorTest {

    private static final String DATABASE = "released11";
    private static final String DUMP = "/tmp/database-1.1.0.sql";
    /** A few hours after the dump, whose idle links live for 30 days. */
    private static final Instant NOW = Instant.parse("2026-12-24T00:00:00Z");
    private static final Duration GRACE = Duration.ofMinutes(10);

    private static final String LINKS_1_1 = """
            SELECT id, code, api_key_id, url, normalized_url_hash, custom_alias, created_at, expires_at, deleted_at,
                   idle_expiry_days, last_visited_at
            FROM links WHERE id <= 11 ORDER BY id""";
    private static final String CLICKS = "SELECT * FROM click_events WHERE id <= 5 ORDER BY id";
    private static final String KEYS_1_1 =
            "SELECT id, name, key_hash, created_at, revoked_at FROM api_keys WHERE id <= 3 ORDER BY id";

    // The statements of 1.1.0. Do not change them together with the service.
    private static final String STATE = """
            (CASE WHEN deleted_at IS NOT NULL THEN 'DELETED'
                  WHEN expires_at <= :now THEN 'EXPIRED'
                  WHEN COALESCE(last_visited_at, created_at) + idle_expiry_days * interval '24 hours' <= :nowLessGrace
                      THEN 'EXPIRED'
                  ELSE 'ACTIVE' END)""";
    private static final String FIND = "SELECT " + STATE + " AS state FROM links WHERE code = :code";
    private static final String FIND_DUPLICATE = """
            SELECT code FROM links
             WHERE api_key_id = :owner AND normalized_url_hash = :hash
               AND (CASE WHEN strpos(url, '#') > 0 THEN substr(url, strpos(url, '#')) ELSE '' END) COLLATE "C" = ''
               AND NOT custom_alias AND deleted_at IS NULL AND\s""" + STATE + " = 'ACTIVE' ORDER BY id LIMIT 1";
    private static final String INSERT = """
            INSERT INTO links
                (code, api_key_id, url, normalized_url_hash, custom_alias, created_at, expires_at, idle_expiry_days)
            VALUES (:code, :owner, :url, :hash, false, :now, NULL, NULL)
            ON CONFLICT (code) DO NOTHING RETURNING\s""" + STATE;
    private static final String STORE_VISIT = """
            UPDATE links SET last_visited_at = :visited
             WHERE code = :code AND COALESCE(last_visited_at, created_at) < :visited""";
    private static final String DELETE = "UPDATE links SET deleted_at = COALESCE(deleted_at, :now) WHERE code = :code";
    private static final String PROVISION = """
            INSERT INTO api_keys (name, key_hash, created_at) VALUES (:name, :hash, :now)
            ON CONFLICT (name) DO UPDATE SET key_hash = EXCLUDED.key_hash, revoked_at = NULL""";

    // The statements that the impact analysis gives for a rollback and for upgrading again.
    private static final String STOP_BLOCKED_LINKS = """
            BEGIN;
            CREATE TABLE IF NOT EXISTS stopped_links (link_id bigint PRIMARY KEY, expires_at timestamptz);
            INSERT INTO stopped_links
              SELECT l.id, l.expires_at FROM links l JOIN api_keys k ON k.id = l.api_key_id
              WHERE l.blocked_at IS NOT NULL OR k.blocked_at IS NOT NULL
            ON CONFLICT DO NOTHING;
            UPDATE links l SET expires_at = '2000-01-01T00:00:00Z' FROM stopped_links s WHERE s.link_id = l.id;
            COMMIT;""";
    private static final String RESTORE_EXPIRY = """
            BEGIN;
            UPDATE links l SET expires_at = s.expires_at FROM stopped_links s WHERE s.link_id = l.id;
            DROP TABLE stopped_links;
            COMMIT;""";

    private static List<Map<String, Object>> linksBefore;
    private static List<Map<String, Object>> clicksBefore;
    private static List<Map<String, Object>> keysBefore;
    private static String url;

    @DynamicPropertySource
    static void releasedDatabase(DynamicPropertyRegistry registry) throws Exception {
        POSTGRES.copyFileToContainer(MountableFile.forClasspathResource("released/database-1.1.0.sql"), DUMP);
        run("createdb", "-U", POSTGRES.getUsername(), DATABASE);
        run("psql", "-q", "-v", "ON_ERROR_STOP=1", "-U", POSTGRES.getUsername(), "-d", DATABASE, "-f", DUMP);
        url = "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), DATABASE);
        JdbcClient released = JdbcClient.create(
                new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
        linksBefore = released.sql(LINKS_1_1).query().listOfRows();
        clicksBefore = released.sql(CLICKS).query().listOfRows();
        keysBefore = released.sql(KEYS_1_1).query().listOfRows();
        registry.add("test.proxied-database-url", () -> url);
    }

    private static void run(String... command) throws Exception {
        ExecResult result = POSTGRES.execInContainer(command);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    @BeforeEach
    void setReleaseTime() {
        clock.set(NOW);
        start = NOW;
    }

    private Optional<String> stateOn11(String code) {
        return jdbc.sql(FIND).param("code", code).params(LinkState.at(clock.instant(), GRACE))
                .query(String.class).optional();
    }

    private Optional<String> duplicateOn11(Key key, String url) {
        return jdbc.sql(FIND_DUPLICATE).param("owner", id(key)).param("hash", Hashes.sha256(url))
                .params(LinkState.at(clock.instant(), GRACE)).query(String.class).optional();
    }

    private String createOn11(Key key, String url) {
        String code = uniqueAlias();
        assertThat(jdbc.sql(INSERT).param("code", code).param("owner", id(key)).param("url", url)
                .param("hash", Hashes.sha256(url)).params(LinkState.at(clock.instant(), GRACE))
                .query(String.class).single()).isEqualTo("ACTIVE");
        return code;
    }

    private int storeVisitOn11(String code, Instant visited) {
        return jdbc.sql(STORE_VISIT).param("code", code).param("visited", LinkRepository.utc(visited)).update();
    }

    private long id(Key key) {
        return jdbc.sql("SELECT id FROM api_keys WHERE name = :name").param("name", key.name())
                .query(Long.class).single();
    }

    @Test
    @DisplayName("SR-18: the upgrade blocks nothing, changes no link, key or click, and links behave as on 1.1 until blocked")
    void keepsReleasedData() {
        assertThat(linksBefore).hasSize(11);
        assertThat(jdbc.sql(LINKS_1_1).query().listOfRows()).usingRecursiveComparison().isEqualTo(linksBefore);
        assertThat(jdbc.sql(CLICKS).query().listOfRows()).usingRecursiveComparison().isEqualTo(clicksBefore);
        assertThat(jdbc.sql(KEYS_1_1).query().listOfRows()).usingRecursiveComparison().isEqualTo(keysBefore);
        assertThat(jdbc.sql("""
                        SELECT (SELECT count(*) FROM links WHERE id <= 11 AND blocked_at IS NOT NULL)
                             + (SELECT count(*) FROM api_keys WHERE id <= 3 AND blocked_at IS NOT NULL)
                             + (SELECT count(*) FROM block_records WHERE link_id <= 11 OR api_key_id <= 3)""")
                .query(Long.class).single()).isZero();

        for (String[] link : new String[][] {{"1000", "guide#install"}, {"1001", "plain"}, {"released-alias", "aliased"},
            {"1002", "fixed"}, {"1005", "idle"}, {"1006", "visited"}, {"1007", "plain"}, {"1008", "former"}}) {
            HttpResponse<String> response = get("/" + link[0]);
            assertThat(response.statusCode()).as(link[0]).isEqualTo(302);
            assertThat(response.headers().firstValue("Location")).contains("https://docs.example/" + link[1]);
        }
        assertThat(follow("1003")).as("expired").isEqualTo(410);
        assertThat(follow("1004")).as("deleted").isEqualTo(410);
        HttpResponse<String> duplicate = create(ALICE, body("https://docs.example/idle"));
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(json(duplicate).get("code").stringValue()).isEqualTo("1005");
        HttpResponse<String> retry = create(ALICE, "{\"url\":\"https://docs.example/retried\"}",
                "Idempotency-Key", "released-retry");
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(json(retry).get("code").stringValue()).isEqualTo("1009");

        // Created before the upgrade, by a key that is still in use and by one that 1.1 had revoked.
        assertThat(blockLink("1000").get("keyName").stringValue()).isEqualTo("alice");
        blockKey(new Key("former", null));
        assertThat(follow("1000")).isEqualTo(410);
        assertThat(follow("1008")).isEqualTo(410);
        assertThat(follow("1001")).isEqualTo(302);
        unblockLink("1000");
        unblockKey(new Key("former", null));
        assertThat(follow("1000")).isEqualTo(302);
        assertThat(follow("1008")).isEqualTo(302);
    }

    @Test
    @DisplayName("SR-18, RK-16: 1.1's statements ignore a block, and what they write during one does no harm on 1.2")
    void statementsOf11DuringBlock() {
        Key key = newKey();
        String blockedUrl = uniqueUrl();
        String code = newIdleLink(key.secret(), blockedUrl);
        blockLink(code);
        assertThat(stateOn11(code)).contains("ACTIVE");
        assertThat(duplicateOn11(key, blockedUrl)).contains(code);

        Instant visited = NOW.plus(Duration.ofDays(20));
        clock.set(visited);
        assertThat(storeVisitOn11(code, visited)).isEqualTo(1);
        assertThat(follow(code)).isEqualTo(410);

        clock.set(visited.plus(Duration.ofDays(31)));
        assertThat(stateOn11(code)).contains("EXPIRED");
        assertThat(duplicateOn11(key, blockedUrl)).isEmpty();
        String second = createOn11(key, blockedUrl);
        assertThat(follow(second)).as("an accepted gap").isEqualTo(302);
        assertThat(json(create(key.secret(), body(blockedUrl))).get("code").stringValue()).isEqualTo(code);

        unblockLink(code);
        assertThat(stateOn11(code)).contains("ACTIVE");
        assertThat(storeVisitOn11(code, visited.plusSeconds(1))).as("an older visit").isZero();
        assertThat(details(key.secret(), code).get("idleExpiresAt").stringValue())
                .isEqualTo(clock.instant().plus(Duration.ofDays(30)).toString());
    }

    @Test
    @DisplayName("SR-7, RK-16: a visit that 1.1 stores ahead of 1.2's clock is not moved back by an unblock")
    void keepsLaterVisitOf11() {
        String code = newIdleLink(ALICE, uniqueUrl());
        blockLink(code);
        Instant later = NOW.plusSeconds(2);
        storeVisitOn11(code, later);
        unblockLink(code);
        assertThat(details(ALICE, code).get("idleExpiresAt").stringValue())
                .isEqualTo(later.plus(Duration.ofDays(30)).toString());
    }

    @Test
    @DisplayName("SR-3, SR-4, RK-16: links that 1.1 creates, deletes or provisions keys for stay under a key block")
    void statementsOf11UnderKeyBlock() {
        Key key = newKey();
        blockKey(key);
        String created = createOn11(key, uniqueUrl());
        assertThat(follow(created)).isEqualTo(410);
        jdbc.sql(PROVISION).param("name", key.name()).param("hash", Hashes.sha256("new" + key.secret()))
                .param("now", LinkRepository.utc(NOW)).update();
        assertThat(lookUpKey(key).get("blocked").booleanValue()).isTrue();

        jdbc.sql(DELETE).param("code", created).param("now", LinkRepository.utc(NOW)).update();
        assertThat(stateOn11(created)).contains("DELETED");
        assertThat(lookUpLink(created).get("status").stringValue()).isEqualTo("deleted");
        unblockKey(key);
        assertThat(lookUpLink(created).get("status").stringValue()).isEqualTo("deleted");
    }

    @Test
    @DisplayName("SR-6, SR-7, RK-16: a key block outlasts 1.1's visits, deletes and duplicate checks, in either order with an unblock")
    void requestsOf11AroundKeyBlock() {
        Key key = newKey();
        String visitedUrl = uniqueUrl();
        String visited = newIdleLink(key.secret(), visitedUrl);
        String untouched = newIdleLink(key.secret(), uniqueUrl());
        String deletedBefore = newIdleLink(key.secret(), uniqueUrl());
        String deletedDuring = newIdleLink(key.secret(), uniqueUrl());
        jdbc.sql(DELETE).param("code", deletedBefore).param("now", LinkRepository.utc(NOW)).update();
        blockKey(key);
        jdbc.sql(DELETE).param("code", deletedDuring).param("now", LinkRepository.utc(NOW)).update();
        clock.set(NOW.plus(Duration.ofDays(29)));
        assertThat(stateOn11(visited)).as("1.1 still redirects").contains("ACTIVE");
        assertThat(storeVisitOn11(visited, clock.instant())).isEqualTo(1);
        clock.set(NOW.plus(Duration.ofDays(31)));
        assertThat(duplicateOn11(key, visitedUrl)).contains(visited);
        assertThat(stateOn11(untouched)).contains("EXPIRED");
        for (String code : List.of(visited, untouched, deletedBefore, deletedDuring)) {
            assertThat(follow(code)).isEqualTo(410);
        }

        unblockKey(key);
        for (String code : List.of(visited, untouched)) {
            assertThat(stateOn11(code)).contains("ACTIVE");
            assertThat(follow(code)).isEqualTo(302);
        }
        for (String code : List.of(deletedBefore, deletedDuring)) {
            assertThat(stateOn11(code)).contains("DELETED");
            assertThat(follow(code)).isEqualTo(410);
        }
        // A visit on 1.1 after the unblock counts on 1.2, and a new block still covers the link.
        Instant later = clock.instant().plus(Duration.ofDays(1));
        clock.set(later);
        assertThat(storeVisitOn11(untouched, later)).isEqualTo(1);
        assertThat(details(key.secret(), untouched).get("idleExpiresAt").stringValue())
                .isEqualTo(later.plus(Duration.ofDays(30)).toString());
        blockKey(key);
        assertThat(follow(untouched)).isEqualTo(410);
    }

    @Test
    @DisplayName("SR-22, RK-16: the rollback statement stops blocked links on 1.1, and upgrading again restores their expiry")
    void rollbackStatements() {
        Key key = newKey();
        String fixed = json(create(key.secret(), """
                {"url": "%s", "expiresAt": "2099-01-01T00:00:00Z"}""".formatted(uniqueUrl()))).get("code").stringValue();
        String plain = newLink(key.secret(), uniqueUrl());
        String deleted = newLink(key.secret(), uniqueUrl());
        String linkBlocked = newLink(ALICE, uniqueUrl());
        String untouched = newLink(ALICE, uniqueUrl());
        blockKey(key);
        blockLink(linkBlocked);

        jdbc.sql(STOP_BLOCKED_LINKS).update();
        String later = createOn11(key, uniqueUrl());
        jdbc.sql(STOP_BLOCKED_LINKS).update();
        for (String code : List.of(fixed, plain, deleted, linkBlocked, later)) {
            assertThat(stateOn11(code)).contains("EXPIRED");
        }
        assertThat(stateOn11(untouched)).contains("ACTIVE");
        jdbc.sql(DELETE).param("code", deleted).param("now", LinkRepository.utc(NOW)).update();

        jdbc.sql(RESTORE_EXPIRY).update();
        for (String code : List.of(fixed, plain, deleted, linkBlocked, later)) {
            assertThat(follow(code)).isEqualTo(410);
        }
        unblockKey(key);
        unblockLink(linkBlocked);
        for (String code : List.of(fixed, plain, linkBlocked, later, untouched)) {
            assertThat(follow(code)).isEqualTo(302);
        }
        assertThat(details(key.secret(), fixed).get("expiresAt").stringValue()).isEqualTo("2099-01-01T00:00:00Z");
        assertThat(status(key.secret(), deleted)).isEqualTo("deleted");
    }

    @Test
    @DisplayName("SR-22, RK-16: Flyway with only the migrations of 1.1 accepts the upgraded database")
    void releasedMigrationsAcceptUpgrade(@TempDir Path released) throws Exception {
        try (Stream<Path> migrations = Files.list(Path.of("src/main/resources/db/migration"))) {
            for (Path file : migrations.filter(path -> path.getFileName().toString().matches("V[1-6]__.*")).toList()) {
                Files.copy(file, released.resolve(file.getFileName()));
            }
        }
        assertThat(Flyway.configure().dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("filesystem:" + released).load().migrate().migrationsExecuted).isZero();
    }
}
