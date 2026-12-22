package com.example.shortener.security;

import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.Hashes;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** The configured API keys, as a hash for each name. Error messages never contain a key. */
@Component
class ApiKeys {

    static final int MIN_KEY_LENGTH = 32;

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Pattern KEY = Pattern.compile("[!-~]+");

    private final Map<String, byte[]> hashesByName = new LinkedHashMap<>();

    ApiKeys(ShortenerProperties properties) {
        Map<String, String> namesByKey = new LinkedHashMap<>();
        int position = 0;
        for (String entry : properties.apiKeys().split(",")) {
            if (entry.isBlank()) {
                continue;
            }
            position++;
            String[] parts = entry.strip().split(":", 2);
            // The name is not quoted either, because it may be a key whose name was forgotten.
            require(parts.length == 2 && NAME.matcher(parts[0]).matches(),
                    "entry " + position + " must be name:key, with a name of letters, digits, '.', '_' or '-'");
            String name = parts[0];
            String key = parts[1];
            require(key.length() >= MIN_KEY_LENGTH && KEY.matcher(key).matches(),
                    "the key named " + name + " must have at least " + MIN_KEY_LENGTH + " printable characters");
            require(namesByKey.put(key, name) == null, "the key named " + name + " also has another name");
            require(hashesByName.put(name, Hashes.sha256(key)) == null, "the name " + name + " is used twice");
        }
    }

    Map<String, byte[]> hashesByName() {
        return hashesByName;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("SHORTENER_API_KEYS is invalid: " + message);
        }
    }
}
