package com.example.shortener.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.TestProperties;
import java.net.InetAddress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What is kept of a visitor's IP address, user agent and referrer. */
class ClickPrivacyTest {

    private static final InetAddress IP = InetAddress.ofLiteral("192.0.2.1");

    private final VisitorHasher hasher = new VisitorHasher(TestProperties.withSalt("a".repeat(32)));

    @Test
    @DisplayName("FR-41, M-59: the hash depends on the IP, the user agent and the salt, and on nothing else")
    void hashesVisitors() {
        long hash = hasher.hash(IP, "agent");
        assertThat(new VisitorHasher(TestProperties.withSalt("a".repeat(32))).hash(IP, "agent")).isEqualTo(hash);
        assertThat(new VisitorHasher(TestProperties.withSalt("b".repeat(32))).hash(IP, "agent")).isNotEqualTo(hash);
        assertThat(hasher.hash(IP, "other")).isNotEqualTo(hash);
        assertThat(hasher.hash(InetAddress.ofLiteral("192.0.2.2"), "agent")).isNotEqualTo(hash);
        assertThat(hasher.hash(IP, null)).isEqualTo(hasher.hash(IP, "")).isNotEqualTo(hash);
    }

    @ParameterizedTest
    @CsvSource({
        "https://News.Example.ORG/story?id=1#top, news.example.org",
        "https://user:pw@example.com:8443/x, example.com",
        "http://192.0.2.7/, 192.0.2.7",
        "'http://[2001:DB8::1]:8080/', [2001:db8::1]",
        "android-app://com.example.reader/, com.example.reader"})
    @DisplayName("FR-40, NFR-10, M-41: only the referrer's lower-case host is kept")
    void keepsReferrerHost(String referrer, String host) {
        assertThat(ReferrerHosts.hostOf(referrer)).isEqualTo(host);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "about:blank", "/relative", "example.com/x", "https://", "https:///path",
        "https://<script>alert(1)</script>/", "https://exa mple.com/", "https://under_score.example/",
        "https://b\u00fccher.example/", "https://a.example\u0000/", "https://%41.example/",
        "http://[fe80::1%25eth0]/"})
    @DisplayName("M-40: an invalid referrer counts as none")
    void rejectsInvalidReferrers(String referrer) {
        assertThat(ReferrerHosts.hostOf(referrer)).isNull();
    }

    @Test
    @DisplayName("M-40: a host of more than 255 characters counts as none")
    void rejectsLongHosts() {
        String host = "a.".repeat(126) + "com";
        assertThat(host).hasSize(255);
        assertThat(ReferrerHosts.hostOf("https://" + host + "/")).isEqualTo(host);
        assertThat(ReferrerHosts.hostOf("https://a" + host + "/")).isNull();
    }
}
