package com.anitec.backend.shared.infrastructure.security;

import com.anitec.backend.identity.domain.VerificationThrottle;
import com.anitec.backend.identity.interfaceapi.VerificationOriginLimiter;
import com.anitec.backend.shared.interfaceapi.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.web.servlet.util.matcher.MvcRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.handler.HandlerMappingIntrospector;

/** Coarse public-demo limits before account lookup or mail; OTP's existing limits also apply. */
final class AcademicRequestLimitFilter extends OncePerRequestFilter {
    private record Rule(MvcRequestMatcher route, VerificationOriginLimiter origins,
                        VerificationOriginLimiter total) {}

    private final List<Rule> rules;
    private final ObjectMapper mapper;

    AcademicRequestLimitFilter(HandlerMappingIntrospector introspector, ObjectMapper mapper) {
        this.mapper = mapper;
        var path = new MvcRequestMatcher.Builder(introspector);
        var mail = new VerificationOriginLimiter(Clock.systemUTC(), 12, Duration.ofDays(1));
        rules = List.of(
                new Rule(path.pattern(HttpMethod.POST, "/api/v1/auth/register"), limiter(4), mail),
                new Rule(path.pattern(HttpMethod.POST, "/api/v1/auth/resend-code"), limiter(4), mail),
                new Rule(path.pattern(HttpMethod.POST, "/api/v1/invitations"), limiter(4), mail),
                new Rule(path.pattern(HttpMethod.POST, "/api/v1/auth/login"), limiter(12), limiter(60)),
                new Rule(path.pattern(HttpMethod.POST, "/api/v1/auth/verify"), limiter(20), limiter(100)));
    }

    private static VerificationOriginLimiter limiter(int perMinute) {
        return new VerificationOriginLimiter(Clock.systemUTC(), perMinute);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        for (var rule : rules) {
            if (!rule.route().matches(request)) continue;
            try {
                rule.origins().check(request.getRemoteAddr(), "origin");
                rule.total().check("instance", "total");
            } catch (VerificationThrottle limit) {
                long seconds = Math.max(1, Duration.between(Instant.now(), limit.retryAt()).toSeconds() + 1);
                response.setStatus(429);
                response.setHeader("Retry-After", Long.toString(seconds));
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.setCharacterEncoding("UTF-8");
                mapper.writeValue(response.getOutputStream(),
                        ApiResponse.error("Demasiadas solicitudes. Intente más tarde.", "ACADEMIC_RATE_LIMIT", null));
                return;
            }
            break;
        }
        chain.doFilter(request, response);
    }
}
