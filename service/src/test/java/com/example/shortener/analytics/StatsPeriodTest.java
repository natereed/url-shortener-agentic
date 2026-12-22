package com.example.shortener.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.example.shortener.links.InvalidRequestException;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class StatsPeriodTest {

    private static final LocalDate TODAY = LocalDate.parse("2030-03-15");

    @ParameterizedTest
    @CsvSource({
        ",,2030-02-14,2030-03-15",
        ",2030-01-30,2030-01-01,2030-01-30",
        "2030-03-01,,2030-03-01,2030-03-15",
        "2030-03-15,,2030-03-15,2030-03-15",
        "2031-01-01,2031-01-01,2031-01-01,2031-01-01",
        "2028-01-01,2028-12-31,2028-01-01,2028-12-31"})
    @DisplayName("FR-43, FR-44: the period is what was asked for, completed with the defaults")
    void accepts(String from, String to, LocalDate first, LocalDate last) {
        assertThat(StatsPeriod.parse(from, to, TODAY)).isEqualTo(new StatsPeriod(first, last));
    }

    @ParameterizedTest
    @CsvSource({
        "'',,from", "2030-1-1,,from", "2030-02-30,,from", "20300101,,from", "+2030-01-01,,from", "0000-01-01,,from",
        "2030-01-01T00:00:00Z,,from", "' 2030-01-01',,from", ",x,to", ",2030-13-01,to", "x,y,from to",
        "2030-01-02,2030-01-01,from", "2030-03-16,,from", "2029-01-01,2030-01-02,from", "2029-03-14,,from"})
    @DisplayName("FR-45, FR-55, M-51: malformed, reversed and too long periods are rejected, naming the parameters")
    void rejects(String from, String to, String fields) {
        InvalidRequestException error = catchThrowableOfType(InvalidRequestException.class,
                () -> StatsPeriod.parse(from, to, TODAY));
        assertThat(error.errors()).extracting(InvalidRequestException.FieldError::field)
                .containsExactly(fields.split(" "));
    }
}
