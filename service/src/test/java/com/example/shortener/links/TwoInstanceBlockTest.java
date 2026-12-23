package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.OperatorTest;
import com.example.shortener.ShortenerApplication;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/** Blocks on one instance and follows links on both, straight after each confirmation. */
class TwoInstanceBlockTest extends OperatorTest {

    private List<Integer> ports;

    private void operate(int instance, String path, String field, String target) {
        String body = action(field, target, REASON);
        assertThat(send(HttpRequest.newBuilder(URI.create("http://localhost:" + ports.get(instance) + path))
                .header("X-Operator-Key", SAM).header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(body)).build()).statusCode()).isEqualTo(200);
    }

    private int follow(int instance, String method, String code) {
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + ports.get(instance) + "/" + code))
                .method(method, BodyPublishers.noBody()).build()).statusCode();
    }

    private void assertEverywhere(int status, String... codes) {
        for (String code : codes) {
            for (int instance = 0; instance < 2; instance++) {
                for (String method : List.of("GET", "HEAD")) {
                    assertThat(follow(instance, method, code)).as("%s on %d", method, instance).isEqualTo(status);
                }
            }
        }
    }

    @Test
    @DisplayName("SR-3, SR-13, M-96, RK-1: a confirmed block is in force on both instances at once, also for links created during it")
    void inForceEverywhere() throws Exception {
        try (ConfigurableApplicationContext second = SpringApplication.run(ShortenerApplication.class,
                "--server.port=0",
                "--shortener.public-base-url=" + BASE_URL,
                "--shortener.visitor-hash-salt=" + SALT,
                "--shortener.api-keys=alice:" + ALICE + ",bob:" + BOB,
                "--shortener.operator.keys=sam:" + SAM,
                "--shortener.database.url=" + POSTGRES.getJdbcUrl(),
                "--shortener.database.username=" + POSTGRES.getUsername(),
                "--shortener.database.password=" + POSTGRES.getPassword(),
                "--shortener.database.pool-size=5",
                "--shortener.rate-limit.redirect-per-minute=1000000")) {
            ports = List.of(port, second.getEnvironment().getRequiredProperty("local.server.port", Integer.class));
            for (int instance = 0; instance < 2; instance++) {
                Key key = newKey();
                String first = newLink(key.secret(), uniqueUrl());
                String other = newLink(key.secret(), uniqueUrl());
                assertEverywhere(302, first, other);

                operate(instance, LINKS + "/block", "code", first);
                assertEverywhere(410, first);
                assertEverywhere(302, other);
                operate(1 - instance, KEYS + "/block", "name", key.name());
                assertEverywhere(410, first, other);
                String later = newLink(key.secret(), uniqueUrl());
                assertEverywhere(410, later);

                operate(instance, KEYS + "/unblock", "name", key.name());
                assertEverywhere(410, first);
                assertEverywhere(302, other, later);
                operate(1 - instance, LINKS + "/unblock", "code", first);
                assertEverywhere(302, first);
            }
            createsDuringBlock();
        }
    }

    /** Creates links on both instances while a key is being blocked. All must be stopped by its confirmation. */
    private void createsDuringBlock() throws Exception {
        Key key = newKey();
        AtomicBoolean confirmed = new AtomicBoolean();
        List<Future<List<String>>> creators = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 3; i++) {
                creators.add(executor.submit(() -> {
                    List<String> codes = new ArrayList<>();
                    do {
                        codes.add(newLink(key.secret(), uniqueUrl()));
                    } while (!confirmed.get());
                    return codes;
                }));
            }
            operate(1, KEYS + "/block", "name", key.name());
            confirmed.set(true);
        }
        for (Future<List<String>> creator : creators) {
            for (String code : creator.get()) {
                assertEverywhere(410, code);
            }
        }
    }
}
