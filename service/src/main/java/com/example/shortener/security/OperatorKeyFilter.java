package com.example.shortener.security;

import com.example.shortener.api.Problem;
import com.example.shortener.api.ProblemType;
import com.example.shortener.links.Operator;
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

/** Requires a valid X-Operator-Key header and makes its operator the authenticated principal. */
class OperatorKeyFilter extends OncePerRequestFilter {

    private final OperatorKeys keys;

    OperatorKeyFilter(OperatorKeys keys) {
        this.keys = keys;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<Operator> operator = keys.find(request.getHeader("X-Operator-Key"));
        if (operator.isEmpty()) {
            refuse(request, response);
            return;
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(operator.get(), null, List.of()));
        SecurityContextHolder.setContext(context);
        chain.doFilter(request, response);
    }

    static void refuse(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Problem.of(ProblemType.UNAUTHORIZED, "A valid operator key is required in the X-Operator-Key header.")
                .write(request, response);
    }
}
