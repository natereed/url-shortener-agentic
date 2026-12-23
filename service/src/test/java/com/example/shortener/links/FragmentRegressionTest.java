package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The bug reported against 1.0: shortening a URL that differs from an earlier one only
 * in its fragment returned the earlier link, so visitors landed on the wrong section.
 */
class FragmentRegressionTest extends IntegrationTest {

    @Test
    @DisplayName("CR-1, CR-44: links to two sections of a page get their own codes and redirect to their own section")
    void sectionsOfOnePageGetTheirOwnLinks() {
        String page = uniqueUrl() + "/guide";
        HttpResponse<String> install = create(ALICE, body(page + "#install"));
        HttpResponse<String> troubleshooting = create(ALICE, body(page + "#troubleshooting"));

        assertThat(install.statusCode()).isEqualTo(201);
        assertThat(troubleshooting.statusCode()).isEqualTo(201);
        assertThat(code(troubleshooting)).isNotEqualTo(code(install));
        assertRedirects(code(install), page + "#install");
        assertRedirects(code(troubleshooting), page + "#troubleshooting");
    }

    @ParameterizedTest
    @CsvSource(delimiter = ' ', value = {"'' #install", "#install ''", "'' #", "#Install #install", "#a%2Fb #a%2fb",
        "#a%62 #ab", "#a #a?b", "#/route/1 #/route/2"})
    @DisplayName("CR-1, CR-3, CR-44: fragments are compared exactly, and an empty one differs from none")
    void anyDifferenceInTheFragmentCounts(String first, String second) {
        String page = uniqueUrl();
        HttpResponse<String> existing = create(ALICE, body(page + first));
        HttpResponse<String> created = create(ALICE, body(page + second));

        assertThat(existing.statusCode()).isEqualTo(201);
        assertThat(created.statusCode()).isEqualTo(201);
        assertRedirects(code(created), page + second);
    }

    private static String code(HttpResponse<String> response) {
        return json(response).get("code").stringValue();
    }

    private void assertRedirects(String code, String url) {
        HttpResponse<String> redirect = get("/" + code);
        assertThat(redirect.statusCode()).isEqualTo(302);
        assertThat(redirect.headers().firstValue("Location")).contains(url);
    }
}
