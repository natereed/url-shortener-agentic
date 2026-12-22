package com.example.shortener.links;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class Hashes {

    private Hashes() {
    }

    public static byte[] sha256(String value) {
        return digest().digest(value.getBytes(StandardCharsets.UTF_8));
    }

    /** Hashes a list of values so that different lists never have the same input; null differs from empty. */
    static byte[] sha256OfAll(String... values) {
        MessageDigest digest = digest();
        for (String value : values) {
            byte[] bytes = value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(value == null ? -1 : bytes.length).flip());
            digest.update(bytes);
        }
        return digest.digest();
    }

    /** A 64-bit advisory lock id. */
    static long lockId(String... values) {
        return ByteBuffer.wrap(sha256OfAll(values)).getLong();
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
