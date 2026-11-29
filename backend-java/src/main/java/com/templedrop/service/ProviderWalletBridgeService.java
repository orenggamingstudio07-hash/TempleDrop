package com.templedrop.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.JsonObject;
import com.templedrop.config.AppProperties;
import com.templedrop.dto.AdminDtos;
import com.templedrop.exception.ApiException;
import com.templedrop.model.ProviderConfigDocument;
import com.templedrop.repository.ProviderConfigRepository;
import in.oreng.gamesdk.ProviderGameServerSDK;
import in.oreng.gamesdk.WalletOperationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Service
public class ProviderWalletBridgeService {
    private final ProviderConfigRepository providerConfigRepository;
    private final ObjectMapper objectMapper;
    private final AppProperties appProperties;
    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    public ProviderWalletBridgeService(
        ProviderConfigRepository providerConfigRepository,
        ObjectMapper objectMapper,
        AppProperties appProperties
    ) {
        this.providerConfigRepository = providerConfigRepository;
        this.objectMapper = objectMapper;
        this.appProperties = appProperties;
    }

    public boolean isOpsEnabled() {
        return appProperties.isOpsEnabled();
    }

    public AdminDtos.PublicProviderConfigResponse getActivePublicConfig() {
        if (!isOpsEnabled()) {
            return new AdminDtos.PublicProviderConfigResponse(false, null, null, null, null, null);
        }
        Optional<ProviderConfigDocument> docOpt = resolveActiveProvider(null);
        if (docOpt.isPresent()) {
            ProviderConfigDocument doc = docOpt.get();
            return new AdminDtos.PublicProviderConfigResponse(
                true,
                doc.getProviderCode(),
                doc.getName(),
                doc.getProviderApiUrl(),
                doc.getGameCode(),
                doc.getCurrency()
            );
        }
        String envUrl = appProperties.getOperationsApiUrl();
        if (envUrl != null && !envUrl.isBlank()) {
            return new AdminDtos.PublicProviderConfigResponse(
                true,
                "default",
                "Default Provider",
                envUrl.trim(),
                "temple-drop",
                "INR"
            );
        }
        return new AdminDtos.PublicProviderConfigResponse(false, null, null, null, null, null);
    }

    public Map<String, Object> getBalance(String sessionToken, String providerCode) {
        ProviderGameServerSDK sdk = buildSdk(providerCode);
        try {
            JsonObject result = sdk.getBalance(sessionToken);
            return toMap(result);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Provider getBalance failed: " + e.getMessage());
        }
    }

    public Map<String, Object> getPlayerProfile(String sessionToken, String providerCode) {
        ProviderGameServerSDK sdk = buildSdk(providerCode);
        try {
            JsonObject result = sdk.getPlayerProfile(sessionToken);
            return toMap(result);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Provider getPlayerProfile failed: " + e.getMessage());
        }
    }

    public Map<String, Object> debit(
        String sessionToken,
        double amount,
        String transactionId,
        String roundId,
        String tableId,
        String providerCode
    ) {
        ProviderGameServerSDK sdk = buildSdk(providerCode);
        try {
            WalletOperationRequest req = WalletOperationRequest.builder()
                .sessionToken(sessionToken)
                .amount(amount)
                .transactionId(transactionId)
                .roundId(roundId)
                .tableId(tableId)
                .build();
            JsonObject result = sdk.debit(req);
            return toMap(result);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Provider debit failed: " + e.getMessage());
        }
    }

    public Map<String, Object> credit(
        String sessionToken,
        double amount,
        String transactionId,
        String roundId,
        String tableId,
        String providerCode
    ) {
        ProviderGameServerSDK sdk = buildSdk(providerCode);
        try {
            WalletOperationRequest req = WalletOperationRequest.builder()
                .sessionToken(sessionToken)
                .amount(amount)
                .transactionId(transactionId)
                .roundId(roundId)
                .tableId(tableId)
                .build();
            JsonObject result = sdk.credit(req);
            return toMap(result);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Provider credit failed: " + e.getMessage());
        }
    }

    private ProviderGameServerSDK buildSdk(String providerCode) {
        if (!isOpsEnabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Operations integration is disabled (OPS_ENABLED=false)");
        }
        Optional<ProviderConfigDocument> docOpt = resolveActiveProvider(providerCode);
        if (docOpt.isPresent()) {
            ProviderConfigDocument doc = docOpt.get();
            if (doc.getGameServerApiKey() == null || doc.getGameServerApiKey().isBlank()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "Provider API key is not configured for " + doc.getName());
            }
            return new ProviderGameServerSDK(doc.getProviderApiUrl(), doc.getGameServerApiKey());
        }

        String envUrl = appProperties.getOperationsApiUrl();
        String envKey = appProperties.getInternalServiceKey();
        if (envUrl != null && !envUrl.isBlank() && envKey != null && !envKey.isBlank()) {
            return new ProviderGameServerSDK(envUrl.trim(), envKey.trim());
        }

        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "No enabled game provider is configured");
    }

    private Optional<ProviderConfigDocument> resolveActiveProvider(String providerCode) {
        if (providerCode != null && !providerCode.isBlank()) {
            Optional<ProviderConfigDocument> byCode = providerConfigRepository.findByProviderCodeIgnoreCase(providerCode.trim());
            if (byCode.isPresent() && byCode.get().isEnabled()) {
                return byCode;
            }
        }
        Optional<ProviderConfigDocument> defaultOpt = providerConfigRepository.findFirstByEnabledTrueAndIsDefaultTrue();
        if (defaultOpt.isPresent()) {
            return defaultOpt;
        }
        return providerConfigRepository.findFirstByEnabledTrueOrderByUpdatedAtDesc();
    }

    private Map<String, Object> toMap(JsonObject jsonObject) throws Exception {
        if (jsonObject == null) return Map.of();
        return objectMapper.readValue(jsonObject.toString(), new TypeReference<Map<String, Object>>() {});
    }

    /**
     * Server-to-server call to operations /api/v1/wallet/* using X-Internal-Key.
     * Retries transient timeouts / 502 / ERR-0020 / ERR-0021 with the exact same payload (same tranid).
     */
    public Map<String, Object> callOperationsWallet(
        String walletSubPath,
        String partnerCode,
        Map<String, Object> payload
    ) {
        if (!isOpsEnabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Operations integration is disabled (OPS_ENABLED=false)");
        }
        Optional<ProviderConfigDocument> docOpt = resolveActiveProvider(partnerCode);
        String baseUrl = docOpt.map(ProviderConfigDocument::getProviderApiUrl)
            .filter(u -> u != null && !u.isBlank())
            .orElse(appProperties.getOperationsApiUrl());
        String internalKey = docOpt.map(ProviderConfigDocument::getGameServerApiKey)
            .filter(k -> k != null && !k.isBlank())
            .orElse(appProperties.getInternalServiceKey());

        if (baseUrl == null || baseUrl.isBlank() || internalKey == null || internalKey.isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Operations API URL or X-Internal-Key is not configured");
        }

        String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String walletPrefix = normalizedBase.contains("/api/") || normalizedBase.endsWith("/api/v1")
            ? normalizedBase + "/wallet"
            : normalizedBase + "/api/v1/wallet";
        String targetUrl = walletPrefix + (walletSubPath.startsWith("/") ? walletSubPath : "/" + walletSubPath);

        String jsonBody;
        try {
            jsonBody = objectMapper.writeValueAsString(payload != null ? payload : Map.of());
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid operations wallet payload");
        }

        int maxAttempts = 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(targetUrl))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Key", internalKey)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                Map<String, Object> parsed = (response.body() != null && !response.body().isBlank())
                    ? objectMapper.readValue(response.body(), new TypeReference<Map<String, Object>>() {})
                    : Map.of("ok", true);

                String code = parsed.get("code") != null ? String.valueOf(parsed.get("code")) : "";
                String msg = parsed.get("error") != null
                    ? String.valueOf(parsed.get("error"))
                    : (parsed.get("message") != null ? String.valueOf(parsed.get("message")) : "Operations wallet error");

                if ("ERR-0011".equals(code) || "ERR-0012".equals(code) || "ERR-0013".equals(code)
                    || msg.contains("ERR-0011") || msg.contains("ERR-0012") || msg.contains("ERR-0013")) {
                    throw new ApiException(HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED: " + msg);
                }

                boolean isTransientCode = "ERR-0020".equals(code) || "ERR-0021".equals(code)
                    || response.statusCode() == 502 || response.statusCode() == 503 || response.statusCode() == 504;

                if (isTransientCode && attempt < maxAttempts) {
                    Thread.sleep(250L * attempt);
                    continue;
                }

                if (response.statusCode() == 400 || Boolean.FALSE.equals(parsed.get("status"))) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, msg);
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new ApiException(HttpStatus.BAD_GATEWAY, "Operations wallet error (" + response.statusCode() + ")");
                }
                return parsed;
            } catch (ApiException ex) {
                throw ex;
            } catch (Exception e) {
                if (attempt < maxAttempts) {
                    try { Thread.sleep(250L * attempt); } catch (InterruptedException ignored) {}
                    continue;
                }
                throw new ApiException(HttpStatus.BAD_GATEWAY, "Operations wallet call failed: " + e.getMessage());
            }
        }
        throw new ApiException(HttpStatus.BAD_GATEWAY, "Operations wallet call failed after retries");
    }

    public boolean hasOperationsConfig(String partnerCode) {
        if (!isOpsEnabled()) {
            return false;
        }
        Optional<ProviderConfigDocument> docOpt = resolveActiveProvider(partnerCode);
        if (docOpt.isPresent()) {
            ProviderConfigDocument doc = docOpt.get();
            if (doc.getProviderApiUrl() != null && !doc.getProviderApiUrl().isBlank()
                && doc.getGameServerApiKey() != null && !doc.getGameServerApiKey().isBlank()) {
                return true;
            }
        }
        String envUrl = appProperties.getOperationsApiUrl();
        String envKey = appProperties.getInternalServiceKey();
        return envUrl != null && !envUrl.isBlank() && envKey != null && !envKey.isBlank();
    }

    public boolean isOperationsLaunch(String launchToken, String partnerCode) {
        return launchToken != null && !launchToken.isBlank()
            && partnerCode != null && !partnerCode.isBlank()
            && hasOperationsConfig(partnerCode);
    }

    public static String buildTransactionId(String gid, String roundId, String suffix) {
        String prefix = (gid != null && !gid.isBlank()) ? gid.trim() + "-" : "";
        return prefix + roundId + "-" + suffix;
    }

    public Long fetchOperationsBalance(String token, String partnerCode) {
        String normalizedPartner = normalizePartnerCode(partnerCode);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("token", token.trim());
        payload.put("partner_code", normalizedPartner);
        Map<String, Object> res = callOperationsWallet("/balance", normalizedPartner, payload);
        if (res.containsKey("status") && !isTruthyStatus(res.get("status"))) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Operations balance check rejected (status!=true)");
        }
        return extractAuthoritativeBalanceCents(res);
    }

    public Long settleOperationsTransfer(
        String token,
        String partnerCode,
        String gid,
        long betCents,
        long winCents,
        String gameType,
        int ttype,
        String roundId,
        String tranId
    ) {
        return settleOperationsTransfer(token, partnerCode, null, gid, betCents, winCents, gameType, ttype, roundId, tranId);
    }

    public Long settleOperationsTransfer(
        String token,
        String partnerCode,
        String userId,
        String gid,
        long betCents,
        long winCents,
        String gameType,
        int ttype,
        String roundId,
        String tranId
    ) {
        String normalizedPartner = normalizePartnerCode(partnerCode);
        Map<String, Object> payload = new LinkedHashMap<>();
        if (token != null && !token.isBlank()) {
            payload.put("token", token.trim());
        } else if (userId != null && !userId.isBlank()) {
            payload.put("user_id", userId.trim());
        } else {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Launch session token or user_id is required");
        }
        payload.put("partner_code", normalizedPartner);
        if (gid != null && !gid.isBlank()) {
            try {
                payload.put("gid", Long.parseLong(gid.trim()));
            } catch (NumberFormatException e) {
                payload.put("gid", gid.trim());
            }
        }
        payload.put("bet", BigDecimal.valueOf(betCents, 2));
        payload.put("win", BigDecimal.valueOf(winCents, 2));
        payload.put("game_type", gameType);
        payload.put("tranid", tranId);
        payload.put("ttype", ttype);
        payload.put("roundid", roundId);

        Map<String, Object> res = callOperationsWallet("/credit-transfer", normalizedPartner, payload);
        if (!isTruthyStatus(res.get("status"))) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Operations credit-transfer did not return status=true");
        }
        return extractAuthoritativeBalanceCents(res);
    }

    public Long refundOperationsTransfer(
        String token,
        String partnerCode,
        String gid,
        long betCents,
        String roundId
    ) {
        String refundTranId = buildTransactionId(gid, roundId, "refund");
        return settleOperationsTransfer(
            token,
            partnerCode,
            gid,
            betCents,
            0L,
            "refund",
            2,
            roundId,
            refundTranId
        );
    }

    public Long extractAuthoritativeBalanceCents(Map<String, Object> res) {
        if (res == null) return null;
        Object raw = res.get("message");
        if (raw == null) raw = res.get("balance");
        if (raw == null) return null;
        try {
            BigDecimal bd = (raw instanceof BigDecimal b)
                ? b
                : (raw instanceof Number n)
                    ? BigDecimal.valueOf(n.doubleValue())
                    : new BigDecimal(String.valueOf(raw).trim());
            return bd.movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isTruthyStatus(Object statusObj) {
        if (statusObj instanceof Boolean b) return b;
        if (statusObj instanceof Number n) return n.intValue() == 1;
        return statusObj != null && "true".equalsIgnoreCase(String.valueOf(statusObj).trim());
    }

    public Map<String, Object> registerLaunchSession(Map<String, Object> launchParams) {
        String token = firstNonBlank(launchParams, "token", "sessionToken");
        if (token.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Launch session token is required");
        }
        String partnerCode = normalizePartnerCode(firstNonBlank(launchParams, "partnerCode", "partner_code"));
        String gid = firstNonBlank(launchParams, "gid");
        String gameCode = firstNonBlank(launchParams, "gameCode", "game_code");
        if (gameCode.isBlank()) gameCode = "temple-drop";
        String username = firstNonBlank(launchParams, "username");
        String userId = firstNonBlank(launchParams, "userId", "user_id");
        String currency = firstNonBlank(launchParams, "currency");
        currency = currency.isBlank() ? "INR" : currency.toUpperCase(Locale.ROOT);
        String lang = firstNonBlank(launchParams, "lang");
        lang = lang.isBlank() ? "en" : lang.toLowerCase(Locale.ROOT);
        String extsess = firstNonBlank(launchParams, "extsess");
        String closeUrl = firstNonBlank(launchParams, "closeUrl", "close_url");

        Optional<ProviderConfigDocument> provider = resolveActiveProvider(partnerCode);

        Long authoritativeBalanceCents = null;
        if (isOperationsLaunch(token, partnerCode)) {
            try {
                authoritativeBalanceCents = fetchOperationsBalance(token, partnerCode);
            } catch (ApiException ex) {
                if (ex.getStatus() == HttpStatus.UNAUTHORIZED) {
                    throw ex;
                }
                // Keep launch non-fatal if operations endpoint is temporarily unreachable
            } catch (Exception ignored) {
                // Keep launch non-fatal if operations endpoint is unreachable in local dev
            }
        }

        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("accepted", true);
        ack.put("opsEnabled", isOpsEnabled());
        ack.put("partnerCode", partnerCode.isBlank() ? null : partnerCode);
        ack.put("gid", gid.isBlank() ? null : gid);
        ack.put("gameCode", gameCode);
        ack.put("username", username.isBlank() ? null : username);
        ack.put("userId", userId.isBlank() ? null : userId);
        ack.put("currency", currency);
        ack.put("lang", lang);
        ack.put("extsess", extsess.isBlank() ? null : extsess);
        ack.put("closeUrl", closeUrl.isBlank() ? null : closeUrl);
        ack.put("providerConfigured", isOpsEnabled() && provider.isPresent());
        if (authoritativeBalanceCents != null) {
            ack.put("authoritativeBalanceCents", authoritativeBalanceCents);
        }
        return ack;
    }

    private static String normalizePartnerCode(String partnerCode) {
        return partnerCode == null ? "" : partnerCode.trim().toUpperCase(Locale.ROOT);
    }

    private static String firstNonBlank(Map<String, Object> map, String... keys) {
        if (map == null || keys == null) return "";
        for (String key : keys) {
            Object val = map.get(key);
            if (val != null) {
                String str = String.valueOf(val).trim();
                if (!str.isBlank() && !"null".equalsIgnoreCase(str)) {
                    return str;
                }
            }
        }
        return "";
    }
}
