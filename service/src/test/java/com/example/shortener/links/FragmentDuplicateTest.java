package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The duplicate check for URLs that share everything but their fragment. */
class FragmentDuplicateTest extends IntegrationTest {

    @Test
    @DisplayName("CR-2: concurrent creates make exactly one link for each fragment")
    void concurrentCreates() throws Exception {
        String page = uniqueUrl();
        List<Future<HttpResponse<String>>> creates = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 60; i++) {
                String url = page + "#part-" + i % 3;
                creates.add(executor.submit(() -> create(ALICE, body(url))));
            }
        }
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> create : creates) {
            responses.add(create.get());
        }
        assertThat(responses).filteredOn(r -> r.statusCode() == 201).hasSize(3);
        assertThat(responses).filteredOn(r -> r.statusCode() == 200).hasSize(57);
        assertThat(responses.stream().map(r -> json(r).get("code").stringValue()).distinct()).hasSize(3);
    }

    @Test
    @DisplayName("CR-1: the longest fragments fit the index and are compared to the last character")
    void longestFragments() {
        // Random, so that the index cannot compress it.
        StringBuilder random = new StringBuilder(uniqueUrl().substring(0, 20) + "#");
        while (random.length() < UrlPolicy.MAX_LENGTH) {
            random.append(UUID.randomUUID().toString().replace("-", ""));
        }
        String prefix = random.substring(0, UrlPolicy.MAX_LENGTH - 1);
        String first = newLink(ALICE, prefix + "x");
        assertThat(newLink(ALICE, prefix + "y")).isNotEqualTo(first);
        assertThat(json(create(ALICE, body(prefix + "x"))).get("code").stringValue()).isEqualTo(first);
    }

    @Test
    @DisplayName("CR-1, R-2: with 10,000 fragments of one page, the duplicate check searches the index for the fragment")
    void usesTheFragmentIndex() {
        String page = uniqueUrl();
        byte[] hash = Hashes.sha256(page);
        long owner = jdbc.sql("SELECT id FROM api_keys WHERE name = 'alice'").query(Long.class).single();
        jdbc.sql("""
                        INSERT INTO links (code, api_key_id, url, normalized_url_hash, custom_alias, created_at)
                        SELECT 'fragment-index-' || n, :owner, :page || '#/route/' || n, :hash, false, now()
                          FROM generate_series(1, 10000) n
                        """)
                .param("owner", owner).param("page", page).param("hash", hash).update();
        jdbc.sql("ANALYZE links").update();

        List<String> plan = jdbc.sql("EXPLAIN " + LinkRepository.FIND_ACTIVE_DUPLICATE)
                .param("owner", owner)
                .param("hash", hash)
                .param("fragment", "#/route/9999")
                .params(LinkState.at(Instant.now(), Duration.ofMinutes(10)))
                .query(String.class).list();

        assertThat(plan).anyMatch(line -> line.contains("links_dedupe_fragment_idx"));
        // The other index conditions belong to the lookup of the owning key's block.
        assertThat(plan).filteredOn(line -> line.contains("Index Cond") && line.contains("api_key_id = "))
                .singleElement().asString().contains("strpos");
        assertThat(json(create(ALICE, body(page + "#/route/9999"))).get("code").stringValue())
                .isEqualTo("fragment-index-9999");
    }
}
