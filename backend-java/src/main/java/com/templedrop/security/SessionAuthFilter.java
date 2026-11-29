package com.templedrop.security;

import com.templedrop.model.SessionDocument;
import com.templedrop.model.UserDocument;
import com.templedrop.repository.SessionRepository;
import com.templedrop.repository.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Component
public class SessionAuthFilter extends OncePerRequestFilter {
    private final SessionRepository sessionRepository;
    private final UserRepository userRepository;

    public SessionAuthFilter(SessionRepository sessionRepository, UserRepository userRepository) {
        this.sessionRepository = sessionRepository;
        this.userRepository = userRepository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
        throws ServletException, IOException {

        String launchToken = request.getHeader("X-Launch-Token");
        boolean authenticated = false;
        if (launchToken != null && !launchToken.isBlank()) {
            UserDocument launchUser = resolveOrCreateLaunchUser(request, launchToken.trim());
            setAuth(launchUser, new org.bson.types.ObjectId(launchUser.getId()));
            authenticated = true;
        }

        if (!authenticated) {
            String token = extractSessionToken(request);
            if (token != null && !token.isBlank()) {
                Optional<SessionDocument> sessionOpt = sessionRepository.findByTokenAndExpiresAtAfter(token, Instant.now());
                if (sessionOpt.isPresent()) {
                    SessionDocument session = sessionOpt.get();
                    Optional<UserDocument> userOpt = userRepository.findById(session.getUserId().toHexString());
                    if (userOpt.isPresent()) {
                        setAuth(userOpt.get(), session.getUserId());
                    }
                }
            }
        }

        filterChain.doFilter(request, response);
    }

    private void setAuth(UserDocument user, org.bson.types.ObjectId userId) {
        AuthenticatedUser principal = new AuthenticatedUser(user, userId);
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
            principal,
            null,
            List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private UserDocument resolveOrCreateLaunchUser(HttpServletRequest request, String launchToken) {
        String partner = Optional.ofNullable(request.getHeader("X-Partner-Code")).orElse("default").trim().toLowerCase(Locale.ROOT);
        String userIdHeader = request.getHeader("X-Launch-User-Id");
        String usernameHeader = request.getHeader("X-Launch-Username");
        String identity = (userIdHeader != null && !userIdHeader.isBlank())
            ? userIdHeader.trim()
            : (usernameHeader != null && !usernameHeader.isBlank())
                ? usernameHeader.trim()
                : shortHash(launchToken);

        String safePartner = partner.replaceAll("[^a-z0-9_-]", "_");
        String safeIdentity = identity.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "_");
        String email = "launch_" + safePartner + "_" + safeIdentity + "@launch.local";

        return userRepository.findByEmail(email).orElseGet(() -> {
            UserDocument doc = new UserDocument();
            doc.setEmail(email);
            doc.setGuest(false);
            doc.setAvatarId("explorer");
            return userRepository.save(doc);
        });
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    public static String extractSessionToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) {
            if (CsrfService.SESSION_COOKIE_NAME.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }
}
