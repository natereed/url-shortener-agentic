package com.example.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.shortener.TestProperties;
import com.example.shortener.links.Operator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class OperatorKeysTest {

    private static final String KEY = "0123456789abcdef0123456789abcdef";

    private static OperatorKeys parse(String value) {
        return new OperatorKeys(TestProperties.withOperators(value));
    }

    @Test
    @DisplayName("SR-9: each configured key belongs to its own operator, and no other value to any")
    void finds() {
        OperatorKeys keys = parse("alex:" + KEY + ",sam:x" + KEY);
        assertThat(keys.find(KEY)).contains(new Operator("alex"));
        assertThat(keys.find("x" + KEY)).contains(new Operator("sam"));
        for (String other : new String[] {null, "", "alex", "alex:" + KEY, KEY + " ", KEY.toUpperCase()}) {
            assertThat(keys.find(other)).isEmpty();
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " , "})
    @DisplayName("SR-19: without configured keys nobody is an operator")
    void emptyList(String value) {
        assertThat(parse(value).find("")).isEmpty();
        assertThat(parse(value).find(KEY)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        KEY, "a:0123456789abcdef0123456789abcde", "a:" + KEY + ",b:" + KEY, "a:" + KEY + ",a:x" + KEY, ":" + KEY})
    @DisplayName("M-82: weak and repeated operator keys and names are rejected without quoting the key")
    void rejects(String value) {
        assertThatThrownBy(() -> parse(value))
                .hasMessageContaining("SHORTENER_OPERATOR_KEYS")
                .hasMessageNotContaining("0123456789abcdef");
    }

    @Test
    @DisplayName("RK-5: printing the configuration shows no operator key")
    void hidesKeys() {
        assertThat(TestProperties.withOperators("alex:" + KEY).operator().toString()).doesNotContain(KEY);
        assertThat(TestProperties.withOperators("alex:" + KEY).toString()).doesNotContain(KEY);
    }
}
