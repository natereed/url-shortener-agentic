package com.example.shortener.redirects;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class RedirectTest extends IntegrationTest {

    @AfterEach
    void repairRecorder() {
        recorder.failing = false;
    }

    @Test
    @DisplayName("FR-26, FR-30, M-4, M-18: redirects to the stored URL whatever the request says")
    void redirects() {
        String url = uniqueUrl() + "?q=a%20b&c=d#frag";
        String code = newLink(ALICE, url);
        HttpResponse<String> response = get("/" + code + "?url=https://evil.example&code=x",
                "Host", "evil.example", "X-Forwarded-Host", "evil.example");
        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(response.headers().allValues("Location")).containsExactly(url);
        assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
        assertThat(response.body()).isEmpty();
        assertThat(response.headers().map().toString()).doesNotContainIgnoringCase("alice", "owner", "click");
    }

    @Test
    @DisplayName("M-7: encoded line breaks in the stored URL stay encoded")
    void keepsLineBreaksEncoded() {
        String url = uniqueUrl() + "/%0d%0aX-Evil:1?a=%0D%0AX-Evil:1";
        HttpResponse<String> response = get("/" + newLink(ALICE, url));
        assertThat(response.headers().firstValue("Location")).contains(url);
        assertThat(response.headers().map()).doesNotContainKey("X-Evil");
    }

    @Test
    @DisplayName("FR-27, FR-28, FR-29, M-17: unknown is 404, expired and deleted are 410, and none reveal the link")
    void reportsMissingAndGone() {
        assertThat(problem(get("/no-such-code"))).isEqualTo("link-not-found");
        for (String malformed : new String[] {"/ab", "/a.b.c", "/favicon.ico", "/a%0d%0ab", "/a%25b", "/x;y"}) {
            HttpResponse<String> response = get(malformed);
            assertThat(response.statusCode()).as(malformed).isEqualTo(404);
            assertThat(problem(response)).isEqualTo("link-not-found");
        }

        String expired = newLink(ALICE, uniqueUrl());
        expire(expired);
        String deleted = newLink(ALICE, uniqueUrl());
        call("DELETE", "/api/v1/links/" + deleted, ALICE, null);
        for (String code : new String[] {expired, deleted}) {
            HttpResponse<String> response = get("/" + code);
            assertThat(response.statusCode()).isEqualTo(410);
            assertThat(problem(response)).isEqualTo("link-gone");
            assertThat(json(response).propertyNames())
                    .containsExactlyInAnyOrder("type", "title", "status", "detail", "instance");
            assertThat(response.body()).doesNotContain("example.com", "alice", "20");
        }
        assertThat(get("/" + newLink(ALICE, uniqueUrl()) + ";x").statusCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("FR-25: codes are case-sensitive")
    void caseSensitive() {
        String alias = uniqueAlias();
        create(ALICE, body(uniqueUrl(), alias));
        assertThat(get("/" + alias.toUpperCase()).statusCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("FR-37 seam: only a GET that redirects reports a click; HEAD has the same headers")
    void reportsClicks() {
        String url = uniqueUrl();
        String code = newLink(ALICE, url);
        String gone = newLink(ALICE, uniqueUrl());
        expire(gone);
        recorder.clicks.clear();
        HttpResponse<String> head = call("HEAD", "/" + code, null, null);
        assertThat(head.statusCode()).isEqualTo(302);
        assertThat(head.headers().firstValue("Location")).contains(url);
        get("/" + gone);
        get("/no-such-code");
        assertThat(recorder.clicks).isEmpty();

        get("/" + code, "User-Agent", "agent", "Referer", "https://ref.example/x");
        assertThat(recorder.clicks).singleElement().satisfies(click -> {
            assertThat(click.clientIp().isLoopbackAddress()).isTrue();
            assertThat(click.userAgent()).isEqualTo("agent");
            assertThat(click.referrer()).isEqualTo("https://ref.example/x");
        });
    }

    @Test
    @DisplayName("NFR-12, NFR-10: a failing recorder does not affect the redirect or log personal data")
    void survivesRecorderFailure(CapturedOutput output) {
        String code = newLink(ALICE, uniqueUrl());
        recorder.failing = true;
        assertThat(get("/" + code, "User-Agent", "secret-agent").statusCode()).isEqualTo(302);
        assertThat(output).contains("Could not record a click").doesNotContain("secret-agent");
    }
}
