package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.OperatorTest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Actions that happen at the same time as each other, or as requests of the owner and of visitors. */
class BlockRaceTest extends OperatorTest {

    private static final Duration IDLE = Duration.ofDays(30);
    private static final int ROUNDS = 10;

    @Autowired
    private VisitWriter writer;

    /** Starts all tasks at once and returns their results. */
    private static <T> List<T> together(List<Callable<T>> tasks) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(tasks.size());
        List<Future<T>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Callable<T> task : tasks) {
                futures.add(executor.submit(() -> {
                    barrier.await();
                    return task.call();
                }));
            }
        }
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) {
            results.add(future.get());
        }
        return results;
    }

    @Test
    @DisplayName("SR-6, SR-7, RK-8: removing both blocks at the same time restores the link with a full idle period")
    void removesBothBlocks() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            clock.set(start);
            boolean linkFirst = round % 2 == 0;
            Key key = newKey();
            String code = newIdleLink(key.secret(), uniqueUrl());
            // The idle deadline, day 30, lies between the two blocks.
            for (boolean link : new boolean[] {linkFirst, !linkFirst}) {
                clock.advance(Duration.ofDays(20));
                if (link) {
                    blockLink(code);
                } else {
                    blockKey(key);
                }
            }
            clock.advance(Duration.ofDays(20));
            together(List.of(() -> unblockLink(code), () -> unblockKey(key)));
            assertThat(status(key.secret(), code)).isEqualTo("active");
            assertThat(details(key.secret(), code).get("idleExpiresAt").stringValue())
                    .isEqualTo(clock.instant().plus(IDLE).toString());
            assertThat(follow(code)).isEqualTo(302);
        }
    }

    @Test
    @DisplayName("SR-13, SR-14, M-98, M-105, RK-12: simultaneous actions on one target are all recorded, in the order in which they took effect")
    void recordsMatchTheState() throws Exception {
        Key key = newKey();
        String code = newLink(key.secret(), uniqueUrl());
        for (String[] target : new String[][] {{LINKS, "code", code, "linkBlocked"},
            {KEYS, "name", key.name(), "blocked"}}) {
            List<Callable<HttpResponse<String>>> actions = IntStream.range(0, 20)
                    .<Callable<HttpResponse<String>>>mapToObj(i -> () -> operate(i % 3 == 0 ? ALEX : SAM, "POST",
                            target[0] + (i % 2 == 0 ? "/block" : "/unblock"), action(target[1], target[2], "no. " + i)))
                    .toList();
            long confirmed = together(actions).stream().peek(response ->
                    assertThat(response.statusCode()).isIn(200, 503)).filter(r -> r.statusCode() == 200).count();
            JsonNode after = json(operate(ALEX, "GET", target[0] + "?" + target[1] + "=" + target[2], null));
            assertThat(after.get("records").size()).as("one record for each confirmation").isEqualTo((int) confirmed);
            boolean blocked = false;
            for (int i = after.get("records").size() - 1; i >= 0; i--) {
                JsonNode record = after.get("records").get(i);
                boolean block = record.get("action").stringValue().equals("block");
                assertThat(record.get("changed").booleanValue()).as(record.toString()).isEqualTo(block != blocked);
                blocked = block;
            }
            assertThat(after.get(target[3]).booleanValue()).isEqualTo(blocked);
            assertThat(follow(code)).isEqualTo(blocked ? 410 : 302);
            operate(ALEX, "POST", target[0] + "/unblock", action(target[1], target[2], REASON));
        }
    }

    @Test
    @DisplayName("SR-12, M-91: creates that run while the link is being blocked return that link and make no second one")
    void createsDuringBlock() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String url = uniqueUrl();
            String code = newLink(ALICE, url);
            long links = linkCount();
            List<Callable<String>> tasks = new ArrayList<>();
            tasks.add(() -> blockLink(code).get("code").stringValue());
            for (int i = 0; i < 6; i++) {
                tasks.add(() -> json(create(ALICE, body(url))).get("code").stringValue());
            }
            assertThat(together(tasks)).containsOnly(code);
            assertThat(linkCount()).isEqualTo(links);
            assertThat(follow(code)).isEqualTo(410);
        }
    }

    @Test
    @DisplayName("SR-5, M-88, M-95: a link that its owner deletes while it is blocked or unblocked stays deleted")
    void deletesDuringActions() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String code = newIdleLink(ALICE, uniqueUrl());
            boolean unblock = round % 2 == 0;
            if (unblock) {
                blockLink(code);
            }
            together(List.of(() -> unblock ? unblockLink(code) : blockLink(code),
                    () -> call("DELETE", "/api/v1/links/" + code, ALICE, null)));
            assertThat(status(ALICE, code)).isEqualTo("deleted");
            unblockLink(code);
            assertThat(status(ALICE, code)).isEqualTo("deleted");
            assertThat(follow(code)).isEqualTo(410);
        }
    }

    @Test
    @DisplayName("SR-7, M-87: visits that are stored while a key is unblocked cost none of its links their new idle period")
    void visitsDuringUnblock() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            clock.set(start);
            Key key = newKey();
            List<String> codes = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                codes.add(newIdleLink(key.secret(), uniqueUrl()));
                assertThat(follow(codes.get(i))).isEqualTo(302);
            }
            blockKey(key);
            clock.advance(Duration.ofDays(45));
            List<Callable<Object>> tasks = List.of(() -> unblockKey(key), () -> {
                writer.storeWaiting();
                return null;
            });
            together(tasks);
            for (String code : codes) {
                assertThat(details(key.secret(), code).get("idleExpiresAt").stringValue())
                        .isEqualTo(clock.instant().plus(IDLE).toString());
            }
        }
    }
}
