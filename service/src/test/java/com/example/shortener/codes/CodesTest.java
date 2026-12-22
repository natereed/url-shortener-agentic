package com.example.shortener.codes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CodesTest {

    @ParameterizedTest
    @CsvSource({"0,0", "9,9", "10,A", "35,Z", "36,a", "61,z", "62,10", "238327,zzz", "238328,1000",
        "9223372036854775807,AzL8n0Y58m7"})
    @DisplayName("FR-21, FR-22: base62 uses digits 0-9, A-Z, a-z, and 62^3 is 1000")
    void encodes(long value, String expected) {
        assertThat(Base62.encode(value)).isEqualTo(expected);
    }

    @Test
    @DisplayName("FR-21: a negative value has no encoding")
    void rejectsNegative() {
        assertThatIllegalArgumentException().isThrownBy(() -> Base62.encode(-1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "A_b-9", "12345678901234567890123456789012", "apis"})
    @DisplayName("FR-3, FR-4: well-formed aliases are allowed")
    void allowsAliases(String alias) {
        assertThat(AliasPolicy.violation(alias)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ab", "123456789012345678901234567890123", "a b", "a.b", "a/b", "abc\n", "caf\u00e9"})
    @DisplayName("FR-4: aliases outside the pattern are not allowed")
    void rejectsShape(String alias) {
        assertThat(AliasPolicy.violation(alias)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"api", "actuator", "health", "metrics", "docs", "swagger-ui", "v3", "static", "admin",
        "login", "error", "webjars"})
    @DisplayName("FR-5, M-11: reserved words are not allowed in any case")
    void rejectsReserved(String word) {
        String mixed = word.substring(0, 1).toUpperCase() + word.substring(1);
        assertThat(ReservedWords.contains(word)).isTrue();
        assertThat(ReservedWords.contains(word.toUpperCase())).isTrue();
        assertThat(AliasPolicy.violation(mixed)).isPresent();
    }
}
