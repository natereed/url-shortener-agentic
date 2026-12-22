package com.example.shortener.codes;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Generates codes from the database sequence. */
@Component
public class CodeSequence {

    private final JdbcClient jdbc;

    CodeSequence(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns the next code that is not a reserved word. An alias may already be using it. */
    public String next() {
        while (true) {
            String code = Base62.encode(
                    jdbc.sql("SELECT nextval('link_code_seq')").query(Long.class).single());
            if (!ReservedWords.contains(code)) {
                return code;
            }
        }
    }
}
