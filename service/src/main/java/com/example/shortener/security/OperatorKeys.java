package com.example.shortener.security;

import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.Hashes;
import com.example.shortener.links.Operator;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** The configured operator keys, as a hash for each name. They are only kept in memory. */
@Component
class OperatorKeys {

    private static final Logger log = LoggerFactory.getLogger(OperatorKeys.class);

    private final Map<String, byte[]> hashesByName;

    OperatorKeys(ShortenerProperties properties) {
        this.hashesByName = ApiKeys.parse("SHORTENER_OPERATOR_KEYS", properties.operator().keys());
        if (hashesByName.isEmpty()) {
            log.warn("SHORTENER_OPERATOR_KEYS is empty, so nobody can block or unblock links");
        }
    }

    Map<String, byte[]> hashesByName() {
        return hashesByName;
    }

    /** Finds the operator that a submitted key belongs to, without a database query. */
    Optional<Operator> find(String key) {
        if (key == null) {
            return Optional.empty();
        }
        byte[] hash = Hashes.sha256(key);
        return hashesByName.entrySet().stream()
                .filter(entry -> MessageDigest.isEqual(entry.getValue(), hash))
                .map(entry -> new Operator(entry.getKey()))
                .findFirst();
    }
}
