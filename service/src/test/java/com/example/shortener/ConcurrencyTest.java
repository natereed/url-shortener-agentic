package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.codes.Base62;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/** Spreads simultaneous requests over two instances of the service that share one database (NFR-19). */
class ConcurrencyTest extends IntegrationTest {

    private static ConfigurableApplicationContext second;

    @BeforeEach
    void startSecondInstance() {
        if (second == null) {
            second = SpringApplication.run(ShortenerApplication.class,
                    "--server.port=0",
                    "--shortener.public-base-url=" + BASE_URL,
                    "--shortener.visitor-hash-salt=" + SALT,
                    "--shortener.api-keys=alice:" + ALICE + ",bob:" + BOB,
                    "--shortener.database.url=" + POSTGRES.getJdbcUrl(),
                    "--shortener.database.username=" + POSTGRES.getUsername(),
                    "--shortener.database.password=" + POSTGRES.getPassword(),
                    "--shortener.database.pool-size=12",
                    "--shortener.rate-limit.api-key-per-minute=1000000",
                    "--shortener.rate-limit.redirect-per-minute=1000000");
        }
    }

    @AfterAll
    static void stopSecondInstance() {
        if (second != null) {
            second.close();
            second = null;
        }
    }

    /** Even requests go to the first instance, and odd ones to the second. */
    private HttpResponse<String> send(int number, String method, String path, String key, String body,
            String idempotencyKey) {
        String target = number % 2 == 0 ? Integer.toString(port)
                : second.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + target + path))
                .header("X-API-Key", key)
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return send(request.build());
    }

    private HttpResponse<String> create(int number, String key, String body, String idempotencyKey) {
        return send(number, "POST", "/api/v1/links", key, body, idempotencyKey);
    }

    /** Runs the numbered tasks at the same moment. */
    private static <T> List<T> together(int count, IntFunction<T> task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int number = i;
                Callable<T> call = () -> {
                    start.await();
                    return task.apply(number);
                };
                futures.add(executor.submit(call));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static List<String> codes(List<HttpResponse<String>> responses) {
        return responses.stream().map(response -> json(response).get("code").stringValue()).toList();
    }

    private static List<HttpResponse<String>> withStatus(List<HttpResponse<String>> responses, int status) {
        return responses.stream().filter(response -> response.statusCode() == status).toList();
    }

    @Test
    @DisplayName("FR-21, FR-26, NFR-19: 200 simultaneous creates by two keys get 200 different, working codes")
    void codesAreUnique() throws Exception {
        String prefix = uniqueUrl();
        long before = linkCount();
        List<HttpResponse<String>> responses = together(200,
                i -> create(i, i % 4 < 2 ? ALICE : BOB, body(prefix + "/" + i), null));
        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(201);
        List<String> codes = codes(responses);
        assertThat(codes).doesNotHaveDuplicates();
        assertThat(linkCount()).isEqualTo(before + 200);
        for (int i = 0; i < codes.size(); i++) {
            assertThat(get("/" + codes.get(i)).headers().firstValue("Location")).contains(prefix + "/" + i);
        }
    }

    @Test
    @DisplayName("FR-6, FR-23, M-14: creates succeed while another key claims the codes that they are about to get")
    void codesAreUniqueDespiteSquatting() throws Exception {
        newLink(ALICE, uniqueUrl());
        long next = 1 + jdbc.sql("SELECT last_value FROM link_code_seq").query(Long.class).single();
        String prefix = uniqueUrl();
        // Half of the requests claim upcoming codes as aliases, and the other half draw codes from the counter.
        List<HttpResponse<String>> responses = together(120, i -> i / 2 % 2 == 0
                ? create(i, BOB, body(prefix + "/" + i, Base62.encode(next + i / 2)), null)
                : create(i, ALICE, body(prefix + "/" + i), null));
        List<HttpResponse<String>> created = withStatus(responses, 201);
        assertThat(codes(created)).doesNotHaveDuplicates();
        for (int i = 0; i < responses.size(); i++) {
            if (i / 2 % 2 == 0) {
                assertThat(responses.get(i).statusCode()).isIn(201, 409);
            } else {
                assertThat(responses.get(i).statusCode()).as("counter create %d", i).isEqualTo(201);
            }
        }
    }

    @Test
    @DisplayName("FR-6, NFR-19: one of many simultaneous requests for an alias wins, whichever key or instance it uses")
    void aliasHasOneWinner() throws Exception {
        String alias = uniqueAlias();
        String prefix = uniqueUrl();
        List<HttpResponse<String>> responses = together(40,
                i -> create(i, i % 4 < 2 ? ALICE : BOB, body(prefix + "/" + i, alias), null));
        assertThat(withStatus(responses, 201)).hasSize(1);
        assertThat(withStatus(responses, 409)).hasSize(39);
        assertThat(get("/" + alias).headers().firstValue("Location"))
                .contains(json(withStatus(responses, 201).getFirst()).get("url").stringValue());
    }

    @Test
    @DisplayName("FR-10, FR-11, NFR-19, M-23, M-50: simultaneous duplicates make one link for each key, across instances")
    void duplicatesMakeOneLinkPerKey() throws Exception {
        String url = uniqueUrl();
        long before = linkCount();
        List<HttpResponse<String>> responses = together(100, i -> create(i, i % 4 < 2 ? ALICE : BOB, body(url), null));
        assertThat(withStatus(responses, 201)).hasSize(2);
        assertThat(withStatus(responses, 200)).hasSize(98);
        assertThat(linkCount()).isEqualTo(before + 2);
        Set<String> alices = new HashSet<>();
        Set<String> bobs = new HashSet<>();
        for (int i = 0; i < responses.size(); i++) {
            (i % 4 < 2 ? alices : bobs).add(json(responses.get(i)).get("code").stringValue());
        }
        assertThat(alices).hasSize(1).doesNotContainAnyElementsOf(bobs);
        assertThat(bobs).hasSize(1);
    }

    @Test
    @DisplayName("FR-17, FR-19, FR-20, NFR-19, M-23: simultaneous idempotent creates make one link for each API key")
    void idempotentCreatesMakeOneLinkPerKey() throws Exception {
        String idempotencyKey = UUID.randomUUID().toString();
        String body = body(uniqueUrl());
        long before = linkCount();
        List<HttpResponse<String>> responses = together(60,
                i -> create(i, i % 4 < 2 ? ALICE : BOB, body, idempotencyKey));
        assertThat(linkCount()).isEqualTo(before + 2);
        List<String> replays = new ArrayList<>();
        for (int first : new int[] {0, 2}) {
            HttpResponse<String> replay = create(0, first == 0 ? ALICE : BOB, body, idempotencyKey);
            assertThat(replay.statusCode()).isEqualTo(201);
            replays.add(replay.body());
            for (int i = 0; i < responses.size(); i++) {
                HttpResponse<String> response = responses.get(i);
                if (i % 4 / 2 * 2 != first) {
                    continue;
                }
                if (response.statusCode() == 409) {
                    assertThat(problem(response)).isEqualTo("idempotency-in-progress");
                } else {
                    assertThat(response.statusCode()).isEqualTo(201);
                    assertThat(response.body()).isEqualTo(replay.body());
                }
            }
        }
        assertThat(replays).doesNotHaveDuplicates();
        assertThat(linkCount()).isEqualTo(before + 2);
    }

    @Test
    @DisplayName("FR-18, FR-19: of simultaneous creates that reuse an Idempotency-Key for different bodies, one succeeds")
    void reusedKeyHasOneWinner() throws Exception {
        String idempotencyKey = UUID.randomUUID().toString();
        String prefix = uniqueUrl();
        long before = linkCount();
        List<HttpResponse<String>> responses = together(30,
                i -> create(i, ALICE, body(prefix + "/" + i), idempotencyKey));
        assertThat(withStatus(responses, 201)).hasSize(1);
        assertThat(responses).filteredOn(response -> response.statusCode() != 201)
                .extracting(HttpResponse::statusCode).isSubsetOf(409, 422);
        assertThat(linkCount()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("FR-29, FR-33, FR-34: simultaneous deletes all succeed, and every later redirect is a 410")
    void concurrentDeletes() throws Exception {
        String code = newLink(ALICE, uniqueUrl());
        List<HttpResponse<String>> responses = together(20,
                i -> send(i, "DELETE", "/api/v1/links/" + code, ALICE, null, null));
        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(204);
        assertThat(together(20, i -> send(i, "GET", "/" + code, ALICE, null, null)))
                .extracting(HttpResponse::statusCode).containsOnly(410);
    }
}
