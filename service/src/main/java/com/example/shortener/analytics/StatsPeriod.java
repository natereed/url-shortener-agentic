package com.example.shortener.analytics;

import com.example.shortener.links.InvalidRequestException;
import com.example.shortener.links.InvalidRequestException.FieldError;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** A period of whole UTC days, both inclusive. */
record StatsPeriod(LocalDate from, LocalDate to) {

    static final int MAX_DAYS = 366;
    private static final int DEFAULT_DAYS = 30;
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /**
     * Applies the defaults and checks the result.
     *
     * @param from the first day as sent by the client, or null
     * @param to the last day as sent by the client, or null
     */
    static StatsPeriod parse(String from, String to, LocalDate today) {
        List<FieldError> errors = new ArrayList<>();
        LocalDate first = parseDate("from", from, errors);
        LocalDate last = parseDate("to", to, errors);
        if (errors.isEmpty()) {
            last = last == null ? today : last;
            first = first == null ? last.minusDays(DEFAULT_DAYS - 1) : first;
            if (first.isAfter(last)) {
                errors.add(new FieldError("from",
                        to == null ? "must not be later than today" : "must not be later than to"));
            } else if (ChronoUnit.DAYS.between(first, last) >= MAX_DAYS) {
                errors.add(new FieldError("from", "must start a period of at most " + MAX_DAYS + " days"));
            }
        }
        if (!errors.isEmpty()) {
            throw new InvalidRequestException(errors);
        }
        return new StatsPeriod(first, last);
    }

    private static LocalDate parseDate(String field, String text, List<FieldError> errors) {
        if (text == null) {
            return null;
        }
        if (DATE.matcher(text).matches()) {
            try {
                LocalDate date = LocalDate.parse(text);
                // Year 0 does not exist, and the default start could fall before it.
                if (date.getYear() > 0) {
                    return date;
                }
            } catch (DateTimeParseException e) {
                // Reported below: the text has the right shape but is not a real date.
            }
        }
        errors.add(new FieldError(field, "must be a date in the form YYYY-MM-DD"));
        return null;
    }
}
