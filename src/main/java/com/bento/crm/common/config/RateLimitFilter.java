package com.bento.crm.common.config;

import com.bento.crm.auth.service.JwtService;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

// Disabled in integration tests (see IntegrationTestBase) -- the signup/auth buckets are scoped
// per-IP with production-appropriate limits (e.g. 5 signups/hour), which a test suite blows
// through in seconds since every MockMvc request comes from the same loopback address.
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.rate-limit.enabled", havingValue = "true", matchIfMissing = true)
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimitConfig rateLimitConfig;
    private final JwtService jwtService;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }
        String path = request.getRequestURI();
        String clientIp = getClientIp(request);
        String authHeader = request.getHeader("Authorization");

        // An agent's token gets its own bucket (by the token's public prefix), so one busy agent
        // neither exhausts the limit of everyone behind the same IP nor escapes it by rotating IPs.
        Bucket bucket = authHeader != null && authHeader.startsWith("Bearer bento_pat_") && authHeader.length() > 32
                ? rateLimitConfig.resolveBucket("pat:" + authHeader.substring(7, 25))
                : selectBucket(request, path, request.getMethod(), clientIp);
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);

        if (probe.isConsumed()) {
            response.addHeader("X-Rate-Limit-Remaining", String.valueOf(probe.getRemainingTokens()));
            filterChain.doFilter(request, response);
        } else {
            long waitForRefill = TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill());
            response.addHeader("X-Rate-Limit-Retry-After-Seconds", String.valueOf(waitForRefill));
            response.setStatus(429);
            response.getWriter().write("Rate limit exceeded. Retry after " + waitForRefill + " seconds.");
        }
    }

    private Bucket selectBucket(HttpServletRequest request, String path, String method, String clientIp) {
        if (path.contains("/auth/login") || path.contains("/auth/password-reset")
                || path.endsWith("/auth/verification") || path.endsWith("/auth/verify-email")) {
            // Unauthenticated, and each either checks a secret or sends an email, so they share
            // the sign-in limit: guessing links and flooding an inbox cost the same as guessing passwords.
            return rateLimitConfig.resolveAuthBucket(clientIp);
        } else if (path.endsWith("/auth/refresh")) {
            return rateLimitConfig.resolveRefreshBucket(clientIp);
        } else if (path.endsWith("/organizations") && "POST".equalsIgnoreCase(method)) {
            return rateLimitConfig.resolveSignupBucket(clientIp);
        } else if (path.contains("/public/invitations") || path.contains("/portal/auth/")) {
            // Unauthenticated and account-creating, so it is bucketed separately from the
            // general limit -- but not as tightly as signup, which a legitimate invitee would
            // trip just by reloading the acceptance page.
            return rateLimitConfig.resolveInvitationBucket(clientIp);
        } else if (path.contains("/public/applications/") && "POST".equalsIgnoreCase(method)) {
            // Unauthenticated and file-storing. Also applies to a signed-in visitor.
            return rateLimitConfig.resolveApplicationBucket(clientIp);
        }
        String userId = authenticatedUserId(request);
        if (userId != null && path.endsWith("/assistant/voice/transcribe")) {
            return rateLimitConfig.resolveTranscriptionBucket(userId);
        }
        return userId != null ? rateLimitConfig.resolveUserBucket(userId) : rateLimitConfig.resolveBucket(clientIp);
    }

    /**
     * The user behind a valid access token (header, or the {@code token} query parameter the SSE
     * streams use), or null. Only a token that verifies earns a per-user bucket, so a forged or
     * expired one stays on the anonymous per-IP limit.
     */
    private String authenticatedUserId(HttpServletRequest request) {
        String authHeader = request.getHeader("Authorization");
        String token = authHeader != null && authHeader.startsWith("Bearer ")
                ? authHeader.substring(7)
                : request.getParameter("token");
        if (token == null || token.isBlank()) {
            return null;
        }
        Claims claims = jwtService.tryParseAccessToken(token);
        return claims != null ? claims.getSubject() : null;
    }

    private String getClientIp(HttpServletRequest request) {
        // getRemoteAddr() is authoritative here: server.forward-headers-strategy=native has
        // Tomcat's RemoteIpValve resolve it from X-Forwarded-For, but only when the request
        // actually arrived through a trusted internal proxy. Parsing the header again in this
        // filter would reopen the spoofing hole, since any client can send the header.
        return request.getRemoteAddr();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        // The bot's webhook is internal and signed; throttling it per IP would only delay the
        // CRM catching up after an outage (the bot's spool retries anyway).
        return path.contains("/actuator") || path.contains("/swagger-ui") || path.contains("/openapi")
                || path.endsWith("/webhooks/baileys");
    }
}
