package com.example.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.example.shortener.TestProperties;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ApiKeysTest {

    private static final String KEY = "0123456789abcdef0123456789abcdef";

    private static ApiKeys parse(String value) {
        return new ApiKeys(TestProperties.with(value, List.of()));
    }

    @Test
    @DisplayName("FR-51: reads name:key entries; a key may contain a colon")
    void parses() {
        assertThat(parse(" a:" + KEY + ", b:x:" + KEY + ",").hashesByName()).containsOnlyKeys("a", "b");
        assertThat(parse("").hashesByName()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        KEY, "a:0123456789abcdef0123456789abcde", "a:" + KEY + ",b:" + KEY, "a:" + KEY + ",a:x" + KEY, ":" + KEY})
    @DisplayName("M-25, M-28: unsafe keys are rejected without quoting them")
    void rejects(String value) {
        assertThatThrownBy(() -> parse(value))
                .hasMessageContaining("SHORTENER_API_KEYS")
                .hasMessageNotContaining("0123456789abcdef");
    }

    @Test
    @DisplayName("M-30: a short key gets 401 without a database query")
    void shortKeyNeedsNoQuery() throws Exception {
        ApiKeyRepository repository = mock();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/links/1000");
        request.addHeader("X-API-Key", KEY.substring(1));
        MockHttpServletResponse response = new MockHttpServletResponse();
        new ApiKeyFilter(repository).doFilter(request, response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(401);
        verifyNoInteractions(repository);
    }
}
