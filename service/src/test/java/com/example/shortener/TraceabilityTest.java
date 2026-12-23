package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Keeps the tests traceable to the requirements and the threat model. */
class TraceabilityTest {

    private static final int REQUIREMENTS = 56;
    private static final int MITIGATIONS = 108;
    private static final int CHANGE_REQUIREMENTS = 50;
    private static final int CHANGE_RISKS = 14;
    private static final int BLOCK_REQUIREMENTS = 23;
    private static final int BLOCK_RISKS = 17;
    private static final Pattern ID = Pattern.compile("\\b(?:FR|M|CR|R|SR|RK)-\\d+\\b");

    @Test
    @DisplayName("CR-46, NFR-31: every requirement, mitigation, change requirement and change risk is named by a test, and no test is switched off")
    void everyIdIsNamed() throws IOException {
        Set<String> named = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src/test/java"))) {
            for (Path file : files.filter(path -> path.toString().endsWith("Test.java")
                    && !path.endsWith("TraceabilityTest.java")).toList()) {
                String source = Files.readString(file);
                Matcher ids = ID.matcher(source);
                while (ids.find()) {
                    named.add(ids.group());
                }
                assertThat(source).as(file.toString()).doesNotContain(
                        "@" + Disabled.class.getSimpleName(), Disabled.class.getName(), "Assumptions", "assumeT", "assumeF");
            }
        }
        List<String> expected = new ArrayList<>();
        IntStream.rangeClosed(1, REQUIREMENTS).forEach(id -> expected.add("FR-" + id));
        IntStream.rangeClosed(1, MITIGATIONS).forEach(id -> expected.add("M-" + id));
        // CR-46 is this test.
        IntStream.rangeClosed(1, CHANGE_REQUIREMENTS).filter(id -> id != 46).forEach(id -> expected.add("CR-" + id));
        IntStream.rangeClosed(1, CHANGE_RISKS).forEach(id -> expected.add("R-" + id));
        IntStream.rangeClosed(1, BLOCK_REQUIREMENTS).forEach(id -> expected.add("SR-" + id));
        IntStream.rangeClosed(1, BLOCK_RISKS).forEach(id -> expected.add("RK-" + id));
        assertThat(named).containsExactlyInAnyOrderElementsOf(expected);
    }
}
