package com.example.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.shortener.TestProperties;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientIpResolverTest {

    private static final List<String> PROXIES = List.of("10.0.0.0/8", "2001:db8::/32", "192.0.2.7");

    private static String resolve(List<String> trusted, String socket, String... forwarded) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(socket);
        for (String header : forwarded) {
            request.addHeader("X-Forwarded-For", header);
        }
        return new ClientIpResolver(TestProperties.with("", trusted)).resolve(request).getHostAddress();
    }

    @Test
    @DisplayName("NFR-6, M-32: forwarded addresses from an untrusted connection are ignored")
    void ignoresUntrusted() {
        assertThat(resolve(List.of(), "10.1.1.1", "1.2.3.4")).isEqualTo("10.1.1.1");
        assertThat(resolve(PROXIES, "198.51.100.1", "1.2.3.4")).isEqualTo("198.51.100.1");
    }

    @Test
    @DisplayName("M-33: takes the rightmost untrusted address, across several headers")
    void takesRightmostUntrusted() {
        assertThat(resolve(PROXIES, "10.1.1.1", "6.6.6.6, 1.2.3.4")).isEqualTo("1.2.3.4");
        assertThat(resolve(PROXIES, "10.1.1.1", "6.6.6.6, 1.2.3.4, 10.2.2.2")).isEqualTo("1.2.3.4");
        assertThat(resolve(PROXIES, "2001:db8::5", "6.6.6.6", "1.2.3.4", "192.0.2.7")).isEqualTo("1.2.3.4");
        assertThat(resolve(PROXIES, "::ffff:10.1.1.1", "1.2.3.4")).isEqualTo("1.2.3.4");
        assertThat(resolve(PROXIES, "10.1.1.1", "10.3.3.3")).isEqualTo("10.3.3.3");
        assertThat(resolve(PROXIES, "10.1.1.1")).isEqualTo("10.1.1.1");
    }

    @Test
    @DisplayName("M-46: an entry that is not an address literal is not resolved and ends the walk")
    void neverResolvesNames() {
        for (String entry : List.of("localhost", "example.com", "", "1.2.3.4:80", "unknown")) {
            assertThat(resolve(PROXIES, "10.1.1.1", "1.2.3.4," + entry + ",10.2.2.2")).isEqualTo("10.1.1.1");
        }
        assertThat(resolve(PROXIES, "10.1.1.1", "localhost, 1.2.3.4")).isEqualTo("1.2.3.4");
    }

    @Test
    @DisplayName("NFR-6: an invalid proxy range stops startup")
    void rejectsInvalidRanges() {
        for (String range : List.of("proxy.example", "10.0.0.0/33", "10.0.0.0/x")) {
            assertThatThrownBy(() -> resolve(List.of(range), "10.1.1.1")).hasMessageContaining(range);
        }
    }
}
