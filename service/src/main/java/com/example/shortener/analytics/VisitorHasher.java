package com.example.shortener.analytics;

import com.example.shortener.config.ShortenerProperties;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** Turns an IP address and user agent into a number that cannot be reversed without the salt. */
@Component
class VisitorHasher {

    private static final String ALGORITHM = "HmacSHA256";

    private final SecretKeySpec key;

    VisitorHasher(ShortenerProperties properties) {
        this.key = new SecretKeySpec(properties.visitorHashSalt().getBytes(StandardCharsets.UTF_8), ALGORITHM);
    }

    /** @param userAgent the raw header, or null, which counts as empty */
    long hash(InetAddress ip, String userAgent) {
        byte[] address = ip.getAddress();
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            // The length keeps an IPv4 address and user agent distinct from an IPv6 address.
            mac.update((byte) address.length);
            mac.update(address);
            if (userAgent != null) {
                mac.update(userAgent.getBytes(StandardCharsets.UTF_8));
            }
            return ByteBuffer.wrap(mac.doFinal()).getLong();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
