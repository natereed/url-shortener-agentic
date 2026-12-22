package com.example.shortener.security;

import com.example.shortener.config.ShortenerProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigInteger;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Finds the address of the client. X-Forwarded-For is only believed when the connection
 * comes from a configured proxy, and no name is ever looked up in DNS.
 */
@Component
public class ClientIpResolver {

    private final List<Range> trustedProxies;

    ClientIpResolver(ShortenerProperties properties) {
        this.trustedProxies = properties.trustedProxies().stream()
                .map(String::strip).filter(range -> !range.isEmpty()).map(Range::parse).toList();
    }

    public InetAddress resolve(HttpServletRequest request) {
        InetAddress socket = parse(request.getRemoteAddr())
                .orElseThrow(() -> new IllegalStateException("The connection has no address"));
        return isTrusted(socket)
                ? resolveForwarded(socket, Collections.list(request.getHeaders("X-Forwarded-For")))
                : socket;
    }

    /**
     * Walks from the nearest proxy towards the client and takes the first untrusted
     * address. Entries further left could have been added by the client itself.
     */
    private InetAddress resolveForwarded(InetAddress socket, List<String> headers) {
        List<String> entries = new ArrayList<>(List.of(String.join(",", headers).split(",")));
        InetAddress nearest = socket;
        for (String entry : entries.reversed()) {
            Optional<InetAddress> address = parse(entry.strip());
            if (address.isEmpty()) {
                return socket;
            }
            nearest = address.get();
            if (!isTrusted(nearest)) {
                return nearest;
            }
        }
        return nearest;
    }

    private boolean isTrusted(InetAddress address) {
        return trustedProxies.stream().anyMatch(range -> range.contains(address));
    }

    /** Parses an address literal. IPv4-mapped IPv6 addresses become IPv4 addresses. */
    private static Optional<InetAddress> parse(String text) {
        int zone = text.indexOf('%');
        try {
            return Optional.of(InetAddress.ofLiteral(zone < 0 ? text : text.substring(0, zone)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private record Range(byte[] network, int prefix) {

        static Range parse(String text) {
            String[] parts = text.split("/", 2);
            InetAddress address = ClientIpResolver.parse(parts[0]).orElseThrow(() -> invalid(text));
            int bits = address.getAddress().length * 8;
            int prefix = bits;
            if (parts.length == 2) {
                if (!parts[1].matches("\\d{1,3}") || Integer.parseInt(parts[1]) > bits) {
                    throw invalid(text);
                }
                prefix = Integer.parseInt(parts[1]);
            }
            return new Range(address.getAddress(), prefix);
        }

        boolean contains(InetAddress address) {
            byte[] bytes = address.getAddress();
            int ignored = network.length * 8 - prefix;
            return bytes.length == network.length
                    && new BigInteger(1, bytes).shiftRight(ignored)
                            .equals(new BigInteger(1, network).shiftRight(ignored));
        }

        private static IllegalStateException invalid(String text) {
            return new IllegalStateException("SHORTENER_TRUSTED_PROXIES has an invalid address or range: " + text);
        }
    }
}
