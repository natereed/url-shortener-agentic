package com.example.shortener.ratelimit;

import com.example.shortener.api.Problem;
import com.example.shortener.security.ClientIpResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.HexFormat;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Limits public requests for each client IP before they reach the database. Everything
 * counts except the operational endpoints, so trying unknown codes uses up the limit too.
 */
public class RedirectLimitFilter extends OncePerRequestFilter {

    private final RateLimiter limiter;
    private final ClientIpResolver clientIps;

    RedirectLimitFilter(RateLimiter limiter, ClientIpResolver clientIps) {
        this.limiter = limiter;
        this.clientIps = clientIps;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator/") || path.startsWith("/v3/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long retryAfter = limiter.tryAcquire(bucketFor(clientIps.resolve(request)));
        if (retryAfter > 0) {
            Problem.rateLimited(retryAfter).write(request, response);
            return;
        }
        chain.doFilter(request, response);
    }

    /** One client usually controls a whole IPv6 /64, so its addresses share a bucket. */
    static String bucketFor(InetAddress address) {
        return address instanceof Inet6Address
                ? HexFormat.of().formatHex(address.getAddress(), 0, 8)
                : address.getHostAddress();
    }
}
