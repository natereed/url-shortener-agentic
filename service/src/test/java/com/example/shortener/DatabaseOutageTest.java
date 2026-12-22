package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Reaches the database through a proxy that the test can cut off. */
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class DatabaseOutageTest extends IntegrationTest {

    private static final Proxy PROXY = new Proxy();

    @DynamicPropertySource
    static void proxied(DynamicPropertyRegistry registry) {
        registry.add("test.proxied-database-url", () -> POSTGRES.getJdbcUrl()
                .replaceFirst("//[^/]+/", "//127.0.0.1:" + PROXY.server.getLocalPort() + "/"));
    }

    @Test
    @DisplayName("NFR-15, NFR-16, M-61: an outage gives 503 and fails only readiness, and ends without a restart")
    void survivesOutage(CapturedOutput output) throws Exception {
        String code = newLink(ALICE, uniqueUrl());
        PROXY.cut();
        for (HttpResponse<String> response : new HttpResponse[] {
            get("/" + code), create(ALICE, body(uniqueUrl())), call("GET", "/api/v1/links/" + code, ALICE, null)}) {
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(problem(response)).isEqualTo("service-unavailable");
            assertThat(response.headers().firstValue("Retry-After")).isPresent();
            assertThat(response.body()).doesNotContain("Exception", "jdbc", "SELECT", "127.0.0.1");
        }
        Instant start = Instant.now();
        assertThat(get("/" + code).statusCode()).isEqualTo(503);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(4));
        assertThat(get("/actuator/health/readiness").statusCode()).isEqualTo(503);
        assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200);
        assertThat(get("/actuator/prometheus").body()).containsPattern(
                "http_server_requests_seconds_count\\{[^}]*status=\"503\"");
        assertThat(output.getAll()).doesNotContain(ALICE);

        PROXY.restore();
        Instant deadline = Instant.now().plusSeconds(20);
        while (get("/actuator/health/readiness").statusCode() != 200 && Instant.now().isBefore(deadline)) {
            Thread.sleep(200);
        }
        assertThat(get("/" + code).statusCode()).isEqualTo(302);
    }

    private static final class Proxy {
        private final ServerSocket server;
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        private volatile boolean open = true;

        Proxy() {
            try {
                server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            Thread.startVirtualThread(this::accept);
        }

        private void accept() {
            while (true) {
                try {
                    Socket client = server.accept();
                    if (!open) {
                        client.close();
                        continue;
                    }
                    Socket database = new Socket(POSTGRES.getHost(), POSTGRES.getMappedPort(5432));
                    sockets.add(client);
                    sockets.add(database);
                    Thread.startVirtualThread(() -> copy(client, database));
                    Thread.startVirtualThread(() -> copy(database, client));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private static void copy(Socket from, Socket to) {
            try (from; to) {
                from.getInputStream().transferTo(to.getOutputStream());
            } catch (IOException e) {
                // Expected when the test cuts the connection.
            }
        }

        void cut() throws IOException {
            open = false;
            for (Socket socket : sockets) {
                socket.close();
            }
        }

        void restore() {
            open = true;
        }
    }
}
