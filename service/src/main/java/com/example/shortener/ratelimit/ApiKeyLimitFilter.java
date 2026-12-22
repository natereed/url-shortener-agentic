package com.example.shortener.ratelimit;

import com.example.shortener.api.Problem;
import com.example.shortener.links.Owner;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Limits each API key's management requests, all operations together. Runs after authentication. */
public class ApiKeyLimitFilter extends OncePerRequestFilter {

    private final RateLimiter limiter;

    ApiKeyLimitFilter(RateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Owner owner = (Owner) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        long retryAfter = limiter.tryAcquire(owner.id());
        if (retryAfter > 0) {
            Problem.rateLimited(retryAfter).write(request, response);
            return;
        }
        chain.doFilter(request, response);
    }
}
