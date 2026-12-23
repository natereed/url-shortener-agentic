package com.example.shortener.security;

import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.Hashes;
import com.example.shortener.links.Owner;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** The configured API keys, as a hash for each name. Error messages never contain a key. */
@Component
class ApiKeys {

    static final int MIN_KEY_LENGTH = 32;

    private static final Pattern KEY = Pattern.compile("[!-~]+");

    private final Map<String, byte[]> hashesByName;

    ApiKeys(ShortenerProperties properties) {
        this.hashesByName = parse("SHORTENER_API_KEYS", properties.apiKeys());
    }

    /**
     * Reads name:key entries into a hash for each name.
     *
     * @param variable the setting that error messages name
     */
    static Map<String, byte[]> parse(String variable, String entries) {
        Map<String, byte[]> hashesByName = new LinkedHashMap<>();
        Map<String, String> namesByKey = new LinkedHashMap<>();
        int position = 0;
        for (String entry : entries.split(",")) {
            if (entry.isBlank()) {
                continue;
            }
            position++;
            String[] parts = entry.strip().split(":", 2);
            // The name is not quoted either, because it may be a key whose name was forgotten.
            require(variable, parts.length == 2 && Owner.isName(parts[0]),
                    "entry " + position + " must be name:key, with a name of letters, digits, '.', '_' or '-'");
            String name = parts[0];
            String key = parts[1];
            require(variable, key.length() >= MIN_KEY_LENGTH && KEY.matcher(key).matches(),
                    "the key named " + name + " must have at least " + MIN_KEY_LENGTH + " printable characters");
            require(variable, namesByKey.put(key, name) == null, "the key named " + name + " also has another name");
            require(variable, hashesByName.put(name, Hashes.sha256(key)) == null, "the name " + name + " is used twice");
        }
        return hashesByName;
    }

    Map<String, byte[]> hashesByName() {
        return hashesByName;
    }

    private static void require(String variable, boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(variable + " is invalid: " + message);
        }
    }
}
