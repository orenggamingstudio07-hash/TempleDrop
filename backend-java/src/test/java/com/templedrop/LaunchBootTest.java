package com.templedrop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.templedrop.config.AppProperties;
import com.templedrop.exception.ApiException;
import com.templedrop.model.SessionDocument;
import com.templedrop.model.UserDocument;
import com.templedrop.repository.ProviderConfigRepository;
import com.templedrop.repository.SessionRepository;
import com.templedrop.repository.UserRepository;
import com.templedrop.security.AuthenticatedUser;
import com.templedrop.security.CsrfService;
import com.templedrop.security.SessionAuthFilter;
import com.templedrop.service.ProviderWalletBridgeService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class LaunchBootTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private ProviderWalletBridgeService createBridgeWithOperationsEnv(boolean opsEnabled) {
        AppProperties props = new AppProperties();
        props.setOpsEnabled(opsEnabled);
        props.setOperationsApiUrl("https://ops.example.test");
        props.setInternalServiceKey("gt_int_test_key");
        ProviderConfigRepository repo = mock(ProviderConfigRepository.class);
        when(repo.findByProviderCodeIgnoreCase(anyString())).thenReturn(Optional.empty());
        when(repo.findFirstByEnabledTrueAndIsDefaultTrue()).thenReturn(Optional.empty());
        when(repo.findFirstByEnabledTrueOrderByUpdatedAtDesc()).thenReturn(Optional.empty());
        return spy(new ProviderWalletBridgeService(repo, new ObjectMapper(), props));
    }

    private ProviderWalletBridgeService createBridgeWithOperationsEnv() {
        return createBridgeWithOperationsEnv(true);
    }

    @Test
    void registerLaunchSessionParsesAllTenParametersAndAuthoritativeBalance() {
        ProviderWalletBridgeService bridge = createBridgeWithOperationsEnv();
        doReturn(250075L).when(bridge).fetchOperationsBalance("tok-123", "ALPHA-TEST");

        Map<String, Object> input = new HashMap<>();
        input.put("token", "tok-123");
        input.put("partner_code", "alpha-test");
        input.put("gid", "42");
        input.put("game_code", "temple-drop");
        input.put("username", "Player9");
        input.put("user_id", "op-user-9");
        input.put("currency", "usd");
        input.put("lang", "EN");
        input.put("extsess", "ext-abc");
        input.put("close_url", "https://lobby.example.test/exit");

        Map<String, Object> ack = bridge.registerLaunchSession(input);

        assertEquals(true, ack.get("accepted"));
        assertEquals("ALPHA-TEST", ack.get("partnerCode"));
        assertEquals("42", ack.get("gid"));
        assertEquals("temple-drop", ack.get("gameCode"));
        assertEquals("Player9", ack.get("username"));
        assertEquals("op-user-9", ack.get("userId"));
        assertEquals("USD", ack.get("currency"));
        assertEquals("en", ack.get("lang"));
        assertEquals("ext-abc", ack.get("extsess"));
        assertEquals("https://lobby.example.test/exit", ack.get("closeUrl"));
        assertEquals(250075L, ack.get("authoritativeBalanceCents"));
    }

    @Test
    void registerLaunchSessionRethrowsUnauthorizedSessionExpired() {
        ProviderWalletBridgeService bridge = createBridgeWithOperationsEnv();
        doThrow(new ApiException(HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED: ERR-0011"))
            .when(bridge).fetchOperationsBalance("expired-tok", "ALPHA-TEST");

        ApiException ex = assertThrows(ApiException.class, () ->
            bridge.registerLaunchSession(Map.of("token", "expired-tok", "partnerCode", "ALPHA-TEST"))
        );
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertTrue(ex.getMessage().contains("SESSION_EXPIRED"));
    }

    @Test
    void buildTransactionIdAndOperationsLaunchDetection() {
        ProviderWalletBridgeService bridge = createBridgeWithOperationsEnv();
        assertTrue(bridge.isOperationsLaunch("tok-1", "ALPHA-TEST"));
        assertFalse(bridge.isOperationsLaunch("", "ALPHA-TEST"));
        assertFalse(bridge.isOperationsLaunch("tok-1", "  "));

        assertEquals("42-round_1-1", ProviderWalletBridgeService.buildTransactionId("42", "round_1", "1"));
        assertEquals("round_1-1", ProviderWalletBridgeService.buildTransactionId("", "round_1", "1"));
        assertEquals("round_1-bn-3", ProviderWalletBridgeService.buildTransactionId(null, "round_1", "bn-3"));
    }

    @Test
    void sessionAuthFilterPrioritizesLaunchTokenOverExistingGuestCookie() throws Exception {
        SessionRepository sessionRepo = mock(SessionRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        SessionAuthFilter filter = new SessionAuthFilter(sessionRepo, userRepo);

        ObjectId guestObjId = new ObjectId();
        SessionDocument cookieSession = new SessionDocument();
        cookieSession.setToken("guest-cookie-tok");
        cookieSession.setUserId(guestObjId);
        cookieSession.setExpiresAt(Instant.now().plusSeconds(3600));
        when(sessionRepo.findByTokenAndExpiresAtAfter(eq("guest-cookie-tok"), any())).thenReturn(Optional.of(cookieSession));

        UserDocument launchUser = new UserDocument();
        ObjectId launchObjId = new ObjectId();
        launchUser.setId(launchObjId.toHexString());
        launchUser.setEmail("launch_alpha-test_op-user-9@launch.local");
        when(userRepo.findByEmail("launch_alpha-test_op-user-9@launch.local")).thenReturn(Optional.of(launchUser));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/game/state");
        req.setCookies(new Cookie(CsrfService.SESSION_COOKIE_NAME, "guest-cookie-tok"));
        req.addHeader("X-Launch-Token", "op-session-token");
        req.addHeader("X-Partner-Code", "ALPHA-TEST");
        req.addHeader("X-Launch-User-Id", "op-user-9");

        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        AuthenticatedUser principal = assertInstanceOf(AuthenticatedUser.class, auth.getPrincipal());
        assertEquals(launchObjId, principal.userObjectId());
        assertEquals("launch_alpha-test_op-user-9@launch.local", principal.user().getEmail());
        verify(sessionRepo, never()).findByTokenAndExpiresAtAfter(anyString(), any());
    }

    @Test
    void settleOperationsTransferRequiresTrueStatusAndFormatsDecimalsCleanly() {
        ProviderWalletBridgeService bridge = createBridgeWithOperationsEnv();

        doReturn(Map.of("status", true, "message", 1015.35))
            .when(bridge).callOperationsWallet(eq("/credit-transfer"), eq("ALPHA-TEST"), any());

        Long bal = bridge.settleOperationsTransfer("tok-1", "alpha-test", "1001", 1050L, 2525L, "spin", 1, "rnd1", "1001-rnd1-1");
        assertEquals(101535L, bal);

        verify(bridge).callOperationsWallet(eq("/credit-transfer"), eq("ALPHA-TEST"), argThat(payload ->
            "ALPHA-TEST".equals(payload.get("partner_code"))
                && "spin".equals(payload.get("game_type"))
                && Integer.valueOf(1).equals(payload.get("ttype"))
                && new java.math.BigDecimal("10.50").equals(payload.get("bet"))
                && new java.math.BigDecimal("25.25").equals(payload.get("win"))
        ));

        doReturn(Map.of("message", 100.0))
            .when(bridge).callOperationsWallet(eq("/credit-transfer"), eq("ALPHA-TEST"), any());

        assertThrows(ApiException.class, () ->
            bridge.settleOperationsTransfer("tok-1", "ALPHA-TEST", "1001", 100L, 0L, "bonus", 1, "rnd2", "1001-rnd2-bn-1")
        );
    }

    @Test
    void refundAndLateUserIdSettlementFollowOperationsSpec() {
        ProviderWalletBridgeService bridge = createBridgeWithOperationsEnv();

        doReturn(Map.of("status", true, "message", 1000.0))
            .when(bridge).callOperationsWallet(eq("/credit-transfer"), eq("ALPHA-TEST"), any());

        Long afterRefund = bridge.refundOperationsTransfer("tok-1", "alpha-test", "1001", 1000L, "rnd8841");
        assertEquals(100000L, afterRefund);

        verify(bridge).callOperationsWallet(eq("/credit-transfer"), eq("ALPHA-TEST"), argThat(payload ->
            "refund".equals(payload.get("game_type"))
                && Integer.valueOf(2).equals(payload.get("ttype"))
                && "1001-rnd8841-refund".equals(payload.get("tranid"))
                && "rnd8841".equals(payload.get("roundid"))
                && Long.valueOf(1001L).equals(payload.get("gid"))
                && new java.math.BigDecimal("10.00").equals(payload.get("bet"))
                && new java.math.BigDecimal("0.00").equals(payload.get("win"))
        ));

        Long afterLateWin = bridge.settleOperationsTransfer(
            null, "ALPHA-TEST", "user_88", "1001", 0L, 2500L, "bonus", 1, "rnd8842", "1001-rnd8842-bn-1"
        );
        assertEquals(100000L, afterLateWin);

        verify(bridge).callOperationsWallet(eq("/credit-transfer"), eq("ALPHA-TEST"), argThat(payload ->
            !payload.containsKey("token")
                && "user_88".equals(payload.get("user_id"))
                && "ALPHA-TEST".equals(payload.get("partner_code"))
                && "bonus".equals(payload.get("game_type"))
        ));
    }

    @Test
    void opsDisabledSkipsAllOperationsCallsEvenWithEnvConfigured() {
        ProviderWalletBridgeService bridge = createBridgeWithOperationsEnv(false);

        assertFalse(bridge.isOpsEnabled());
        assertFalse(bridge.hasOperationsConfig("ALPHA-TEST"));
        assertFalse(bridge.isOperationsLaunch("tok-1", "ALPHA-TEST"));
        assertFalse(bridge.getActivePublicConfig().enabled());

        Map<String, Object> ack = bridge.registerLaunchSession(Map.of(
            "token", "tok-1",
            "partner_code", "ALPHA-TEST",
            "username", "Player1"
        ));
        assertEquals(true, ack.get("accepted"));
        assertEquals(false, ack.get("opsEnabled"));
        assertEquals(false, ack.get("providerConfigured"));
        assertNull(ack.get("authoritativeBalanceCents"));
        verify(bridge, never()).fetchOperationsBalance(anyString(), anyString());

        ApiException ex = assertThrows(ApiException.class, () ->
            bridge.callOperationsWallet("/credit-transfer", "ALPHA-TEST", Map.of())
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatus());
    }
}
