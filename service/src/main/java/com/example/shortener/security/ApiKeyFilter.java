package com.example.shortener.security;

import com.example.shortener.api.Problem;
import com.example.shortener.api.ProblemType;
import com.example.shortener.links.Hashes;
import com.example.shortener.links.Owner;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Requires a valid X-API-Key header and makes its owner the authenticated principal. */
class ApiKeyFilter extends OncePerRequestFilter {

    private final ApiKeyRepository repository;

    ApiKeyFilter(ApiKeyRepository repository) {
        this.repository = repository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<Owner> owner = authenticate(request.getHeader("X-API-Key"));
        if (owner.isEmpty()) {
            Problem.of(ProblemType.UNAUTHORIZED).write(request, response);
            return;
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(owner.get(), null, List.of()));
        SecurityContextHolder.setContext(context);
        chain.doFilter(request, response);
    }

    private Optional<Owner> authenticate(String key) {
        // Such a key cannot have been provisioned, so do not spend a query on it.
        if (key == null || key.length() < ApiKeys.MIN_KEY_LENGTH) {
            return Optional.empty();
        }
        return repository.findActive(Hashes.sha256(key));
    }
}
