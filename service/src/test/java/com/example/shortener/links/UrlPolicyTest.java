package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.shortener.links.UrlPolicy.InvalidUrlException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class UrlPolicyTest {

    private final UrlPolicy policy = new UrlPolicy("sho.rt");

    @ParameterizedTest
    @CsvSource(delimiter = ' ', value = {
        "HTTPS://Example.COM/Path?Q=A https://example.com/Path?Q=A",
        "http://example.com:80/ http://example.com/",
        "https://example.com:443/ https://example.com/",
        "https://example.com:0443/ https://example.com/",
        "http://example.com:443/ http://example.com:443/",
        "https://example.com:80/ https://example.com:80/",
        "https://example.com:/a https://example.com/a",
        "https://example.com/a#b https://example.com/a",
        "https://example.com#b https://example.com",
        "https://example.com?x=1#y?z https://example.com?x=1",
        "https://example.com/a/../b%2f?b=2&a=1 https://example.com/a/../b%2f?b=2&a=1",
        "http://[2001:DB8::1]:8080/ http://[2001:db8::1]:8080/"})
    @DisplayName("FR-16: normalizes scheme, host, default port and fragment, and nothing else")
    void normalizes(String url, String expected) throws InvalidUrlException {
        assertThat(policy.check(url).normalized()).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = ' ', value = {
        "https://example.com/a ''", "https://example.com/a# #", "HTTPS://Example.COM/a#Part%2f1 #Part%2f1",
        "https://example.com#b #b", "https://example.com?x=1#y?z #y?z"})
    @DisplayName("CR-3: returns the fragment exactly as submitted")
    void returnsFragment(String url, String fragment) throws InvalidUrlException {
        assertThat(policy.check(url).fragment()).isEqualTo(fragment);
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", "data:text/html,x", "file:///etc/passwd", "ftp://example.com/",
        "example.com", "//example.com/", "", "http", "mailto:a@example.com"})
    @DisplayName("FR-12, M-1: only absolute http and https URLs are valid")
    void rejectsSchemes(String url) {
        assertInvalid(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http:///path", "http://", "http:example.com", "http://:80/", "http://?x",
        "http://exa\\mple.com/", "https:\\\\example.com", "https://ex\u00e4mple.com/", "https://example.com/\u00e4",
        "http://example.com:65536/", "http://example.com:0/", "http://example.com:x/", "http://a:1:2/",
        "http://a..b/", "http://.a/", "http://[::1/", "http://[zz]/", "http://[1.2.3.4]/", "http://a b/",
        "http://example.com/%zz", "http://example.com/<x>"})
    @DisplayName("FR-12, M-2: malformed URLs and URLs without a host are invalid")
    void rejectsMalformed(String url) {
        assertInvalid(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://user@example.com/", "https://user:pass@example.com/", "https://@example.com/",
        "https://bank.example@evil.example"})
    @DisplayName("FR-14, M-3: user information is invalid")
    void rejectsUserInfo(String url) {
        assertThatThrownBy(() -> policy.check(url)).hasMessageContaining("user information");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://sho.rt/1000", "http://SHO.RT", "https://sho.rt:8443/", "https://sho.rt./x"})
    @DisplayName("FR-15, M-5: the service's own host is invalid in every spelling")
    void rejectsOwnHost(String url) {
        assertThatThrownBy(() -> policy.check(url)).hasMessageContaining("this service");
    }

    @Test
    @DisplayName("FR-15: other hosts that contain the own host are valid, and IPv6 spellings are compared by value")
    void comparesWholeHost() throws InvalidUrlException {
        assertThat(policy.check("https://www.sho.rt/").host()).isEqualTo("www.sho.rt");
        assertThatThrownBy(() -> new UrlPolicy("[::1]").check("http://[0:0:0:0:0:0:0:1]/"))
                .hasMessageContaining("this service");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.com/\r\nX: y", "https://example.com/\n", "https://example.com/\u0000",
        "https://example.com/\t", "https://example.com/\u007f", "https://example.com%0d%0a/", "https://ex%41mple.com/"})
    @DisplayName("NFR-5, M-6: control characters and an encoded host are invalid")
    void rejectsControlCharacters(String url) {
        assertInvalid(url);
    }

    @Test
    @DisplayName("FR-13, M-49: 2,048 characters are valid and 2,049 are not")
    void limitsLength() throws InvalidUrlException {
        String longest = "https://example.com/" + "a".repeat(2048 - 20);
        assertThat(policy.check(longest).normalized()).hasSize(2048);
        assertInvalid(longest + "a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://169.254.169.254/", "http://localhost:5432/", "http://no-such-host.invalid/",
        "http://my_app.internal/", "http://xn--exmple-cua.com/"})
    @DisplayName("M-10: private and unresolvable hosts are valid")
    void acceptsAnyHost(String url) throws InvalidUrlException {
        assertThat(policy.check(url).normalized()).isEqualTo(url);
    }

    private void assertInvalid(String url) {
        assertThatThrownBy(() -> policy.check(url)).isInstanceOf(InvalidUrlException.class);
    }
}
