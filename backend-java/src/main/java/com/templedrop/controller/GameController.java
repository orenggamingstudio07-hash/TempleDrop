package com.templedrop.controller;

import com.templedrop.config.GameConfig;
import com.templedrop.dto.AdminDtos;
import com.templedrop.dto.GameDtos;
import com.templedrop.exception.ApiException;
import com.templedrop.model.GameConfigVersionDocument;
import com.templedrop.security.AuthenticatedUser;
import com.templedrop.service.GameConfigService;
import com.templedrop.service.GameService;
import com.templedrop.service.IdempotencyService;
import com.templedrop.service.ProviderWalletBridgeService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

@RestController
@RequestMapping("/api/game")
public class GameController {
    private final GameService gameService;
    private final IdempotencyService idempotencyService;
    private final ProviderWalletBridgeService providerWalletBridgeService;
    private final GameConfigService gameConfigService;
    private final TransactionTemplate transactionTemplate;

    public GameController(
        GameService gameService,
        IdempotencyService idempotencyService,
        ProviderWalletBridgeService providerWalletBridgeService,
        GameConfigService gameConfigService,
        PlatformTransactionManager transactionManager
    ) {
        this.gameService = gameService;
        this.idempotencyService = idempotencyService;
        this.providerWalletBridgeService = providerWalletBridgeService;
        this.gameConfigService = gameConfigService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @GetMapping("/config")
    public Map<String, Object> getConfig() {
        GameConfigVersionDocument live = gameConfigService.getPublishedConfig();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("TITLE", GameConfig.TITLE);
        config.put("CURRENCY_SYMBOL", GameConfig.CURRENCY_SYMBOL);
        config.put("ROWS", GameConfig.ROWS);
        config.put("SLOTS_COUNT", GameConfig.SLOTS_COUNT);
        config.put("STEPS_COUNT", GameConfig.STEPS_COUNT);
        config.put("BUMPER_PEGS", GameConfig.BUMPER_PEGS);
        config.put("INITIAL_BALANCE_CENTS", GameConfig.INITIAL_BALANCE_CENTS);
        config.put("OPS_ENABLED", providerWalletBridgeService.isOpsEnabled());
        config.put("GAME_ENABLED", live.isGameEnabled());
        config.put("CONFIG_VERSION", live.getVersion());
        config.put("MIN_BET_CENTS", live.getMinBetCents());
        config.put("MAX_TOTAL_BET_CENTS", live.getMaxTotalBetCents());
        config.put("PAYOUT_CAP_CENTS", live.getPayoutCapCents());
        config.put("BET_PER_BALL_OPTIONS_CENTS", live.getBetPerBallOptionsCents());
        config.put("BALLS_PER_DROP_OPTIONS", live.getBallsPerDropOptions());
        config.put("DEFAULT_BET_PER_BALL_CENTS", live.getDefaultBetPerBallCents());
        config.put("DEFAULT_BALLS_PER_DROP", live.getDefaultBallsPerDrop());
        config.put("ENERGY_PER_BUMPER_HIT", GameConfig.ENERGY_PER_BUMPER_HIT);
        config.put("ENERGY_THRESHOLD_FOR_BONUS", GameConfig.ENERGY_THRESHOLD_FOR_BONUS);
        config.put("BONUS_INITIAL_BALLS", GameConfig.BONUS_INITIAL_BALLS);
        config.put("BONUS_RETRIGGER_BALLS", GameConfig.BONUS_RETRIGGER_BALLS);
        config.put("BONUS_MAX_TOTAL_BALLS", GameConfig.BONUS_MAX_TOTAL_BALLS);
        config.put("FREE_SPIN_ENABLED", live.isFreeSpinEnabled());
        config.put("SPIN_POINTS_PER_HIT", live.getSpinPointsPerHit());
        config.put("SPIN_POINTS_THRESHOLD", live.getSpinPointsThreshold());
        config.put("CARRY_FORWARD_POINTS", live.isCarryForwardPoints());
        config.put("SLOTS", live.getSlots().stream()
            .map(s -> new GameConfig.SlotDef(s.getIndex(), s.getLabel(), s.getNum(), s.getDen(), s.isSpin(), s.getColor()))
            .toList());
        config.put("WHEEL_OUTCOMES", live.getWheelOutcomes().stream()
            .map(w -> new GameConfig.WheelOutcomeDef(
                w.getId(), w.getLabel(), w.getWedgeLabel(), w.getNum(), w.getDen(), false, Math.max(1, w.getWeightBps() / 100), w.getColor()
            ))
            .toList());
        config.put("AUTO_DROP_COUNTS", live.getAutoDropCounts());
        config.put("MAX_AUTO_DROP_COUNT", live.getMaxAutoDropCount());
        config.put("AVATARS", GameConfig.AVATARS);

        Map<String, Object> mathDoc = new LinkedHashMap<>();
        mathDoc.put("rtpProfile", "Arcade Demo Payout Profile");
        mathDoc.put("boardRows", 14);
        mathDoc.put("landingSlots", 15);
        mathDoc.put("expectedBaseRtpPercentage", 86.4);
        mathDoc.put("expectedWheelContributionPercentage", 5.8);
        mathDoc.put("expectedBonusContributionPercentage", 6.2);
        mathDoc.put("totalExpectedRtpPercentage", 98.4);
        mathDoc.put("disclaimer", "All credits are virtual arcade demo tokens with zero cash value. Outlays, multipliers, and probabilities are tuned for entertainment.");
        mathDoc.put("sharedPayoutCapCredits", GameConfig.PAYOUT_CAP_CENTS / 100);
        mathDoc.put("maxBonusBallsPerSession", GameConfig.BONUS_MAX_TOTAL_BALLS);

        return Map.of("config", config, "mathDocumentation", mathDoc);
    }

    @GetMapping("/state")
    public GameDtos.GameStateResponse getState(
        @AuthenticationPrincipal AuthenticatedUser authUser,
        @RequestHeader(value = "X-Launch-Token", required = false) String launchToken,
        @RequestHeader(value = "X-Partner-Code", required = false) String partnerCode
    ) {
        syncLaunchWalletIfConfigured(authUser, launchToken, partnerCode);
        return gameService.getState(authUser.user(), authUser.userObjectId());
    }

    @PostMapping("/drop")
    public ResponseEntity<GameDtos.DropResponse> drop(
        @AuthenticationPrincipal AuthenticatedUser authUser,
        @RequestHeader(value = "x-idempotency-key", required = false) String idempotencyKey,
        @RequestHeader(value = "X-Launch-Token", required = false) String launchToken,
        @RequestHeader(value = "X-Partner-Code", required = false) String partnerCode,
        @RequestHeader(value = "X-Launch-Gid", required = false) String launchGid,
        @RequestHeader(value = "X-Launch-User-Id", required = false) String launchUserId,
        @Valid @RequestBody GameDtos.DropRequest req
    ) {
        IdempotencyService.ExecutionResult<GameDtos.DropResponse> result = idempotencyService.execute(
            authUser.userObjectId(),
            "drop",
            idempotencyKey,
            req,
            GameDtos.DropResponse.class,
            () -> {
                syncLaunchWalletIfConfigured(authUser, launchToken, partnerCode);
                boolean opsLaunch = providerWalletBridgeService.isOperationsLaunch(launchToken, partnerCode);
                String deterministicRoundId = (opsLaunch && idempotencyKey != null && !idempotencyKey.isBlank())
                    ? buildDeterministicRoundId(authUser.userObjectId().toHexString(), idempotencyKey)
                    : null;

                AtomicReference<GameDtos.DropResponse> settledRef = new AtomicReference<>();
                try {
                    return transactionTemplate.execute(status -> {
                        GameDtos.DropResponse dropRes = gameService.processDrop(
                            authUser.userObjectId(),
                            req,
                            deterministicRoundId
                        );
                        Long authBal = settleLaunchWalletIfConfigured(
                            authUser,
                            launchToken,
                            partnerCode,
                            launchUserId,
                            launchGid,
                            dropRes.totalBetCents(),
                            0L,
                            "spin",
                            dropRes.roundId(),
                            "1"
                        );
                        if (opsLaunch && dropRes.grossPayoutCents() > 0) {
                            try {
                                Long winBal = settleLaunchWalletIfConfigured(
                                    authUser,
                                    launchToken,
                                    partnerCode,
                                    launchUserId,
                                    launchGid,
                                    0L,
                                    dropRes.grossPayoutCents(),
                                    "spin",
                                    dropRes.roundId(),
                                    "2"
                                );
                                if (winBal != null) {
                                    authBal = winBal;
                                }
                            } catch (RuntimeException winEx) {
                                try {
                                    providerWalletBridgeService.refundOperationsTransfer(
                                        launchToken,
                                        partnerCode,
                                        launchGid,
                                        dropRes.totalBetCents(),
                                        dropRes.roundId()
                                    );
                                } catch (Exception ignored) {
                                    // Best-effort abort refund if win credit fails
                                }
                                throw winEx;
                            }
                        }
                        GameDtos.DropResponse finalRes = dropRes;
                        if (authBal != null) {
                            finalRes = new GameDtos.DropResponse(
                                dropRes.roundId(),
                                dropRes.type(),
                                dropRes.betPerBallCents(),
                                dropRes.ballCount(),
                                dropRes.totalBetCents(),
                                dropRes.balls(),
                                dropRes.grossPayoutCents(),
                                dropRes.netPayoutCents(),
                                dropRes.payoutCapReached(),
                                authBal,
                                dropRes.spinPoints(),
                                dropRes.energyPoints(),
                                dropRes.pendingFeatures(),
                                dropRes.activeBonus(),
                                dropRes.serverTime()
                            );
                        }
                        if (opsLaunch) {
                            settledRef.set(finalRes);
                        }
                        return finalRes;
                    });
                } catch (TransactionException commitEx) {
                    GameDtos.DropResponse aborted = settledRef.get();
                    if (aborted != null && aborted.totalBetCents() > 0) {
                        try {
                            providerWalletBridgeService.refundOperationsTransfer(
                                launchToken,
                                partnerCode,
                                launchGid,
                                aborted.totalBetCents(),
                                aborted.roundId()
                            );
                        } catch (Exception ignored) {
                            // Best-effort abort refund
                        }
                    }
                    throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Round aborted during settlement commit");
                }
            }
        );

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.statusCode());
        if (result.cacheHit()) {
            builder.header("X-Cache-Lookup", "HIT");
        }
        return builder.body(result.body());
    }

    @PostMapping("/spin")
    public ResponseEntity<GameDtos.SpinResponse> spin(
        @AuthenticationPrincipal AuthenticatedUser authUser,
        @RequestHeader(value = "x-idempotency-key", required = false) String idempotencyKey,
        @RequestHeader(value = "X-Launch-Token", required = false) String launchToken,
        @RequestHeader(value = "X-Partner-Code", required = false) String partnerCode,
        @RequestHeader(value = "X-Launch-Gid", required = false) String launchGid,
        @RequestHeader(value = "X-Launch-User-Id", required = false) String launchUserId,
        @RequestBody(required = false) Map<String, Object> body
    ) {
        IdempotencyService.ExecutionResult<GameDtos.SpinResponse> result = idempotencyService.execute(
            authUser.userObjectId(),
            "spin",
            idempotencyKey,
            body != null ? body : Map.of(),
            GameDtos.SpinResponse.class,
            () -> transactionTemplate.execute(status -> {
                GameDtos.SpinResponse spinRes = gameService.spinWheel(authUser.userObjectId());
                Long authBal = settleLaunchWalletIfConfigured(
                    authUser,
                    launchToken,
                    partnerCode,
                    launchUserId,
                    launchGid,
                    0L,
                    spinRes.grossPayoutCents(),
                    "freespin",
                    spinRes.originRoundId(),
                    "fs-" + spinRes.featureId()
                );
                if (authBal != null) {
                    return new GameDtos.SpinResponse(
                        spinRes.featureId(),
                        spinRes.originRoundId(),
                        spinRes.outcome(),
                        spinRes.angleTargetDegrees(),
                        spinRes.grossPayoutCents(),
                        spinRes.payoutCapReached(),
                        authBal,
                        spinRes.pendingFeatures(),
                        spinRes.activeBonus()
                    );
                }
                return spinRes;
            })
        );

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.statusCode());
        if (result.cacheHit()) {
            builder.header("X-Cache-Lookup", "HIT");
        }
        return builder.body(result.body());
    }

    @PostMapping("/bonus/drop")
    public ResponseEntity<GameDtos.BonusDropResponse> bonusDrop(
        @AuthenticationPrincipal AuthenticatedUser authUser,
        @RequestHeader(value = "x-idempotency-key", required = false) String idempotencyKey,
        @RequestHeader(value = "X-Launch-Token", required = false) String launchToken,
        @RequestHeader(value = "X-Partner-Code", required = false) String partnerCode,
        @RequestHeader(value = "X-Launch-Gid", required = false) String launchGid,
        @RequestHeader(value = "X-Launch-User-Id", required = false) String launchUserId,
        @RequestBody(required = false) Map<String, Object> body
    ) {
        IdempotencyService.ExecutionResult<GameDtos.BonusDropResponse> result = idempotencyService.execute(
            authUser.userObjectId(),
            "bonus_drop",
            idempotencyKey,
            body != null ? body : Map.of(),
            GameDtos.BonusDropResponse.class,
            () -> transactionTemplate.execute(status -> {
                GameDtos.BonusDropResponse bonusRes = gameService.processBonusDrop(authUser.userObjectId());
                int ballNum = Math.max(1, bonusRes.totalBallsGranted() - bonusRes.remainingBalls());
                Long authBal = settleLaunchWalletIfConfigured(
                    authUser,
                    launchToken,
                    partnerCode,
                    launchUserId,
                    launchGid,
                    0L,
                    bonusRes.grossPayoutCents(),
                    "bonus",
                    bonusRes.originRoundId(),
                    "bn-" + ballNum
                );
                if (authBal != null) {
                    return new GameDtos.BonusDropResponse(
                        bonusRes.bonusSessionId(),
                        bonusRes.originRoundId(),
                        bonusRes.betPerBallCents(),
                        bonusRes.ball(),
                        bonusRes.additionalBallsGranted(),
                        bonusRes.remainingBalls(),
                        bonusRes.totalBallsGranted(),
                        bonusRes.bonusEnergy(),
                        bonusRes.accumulatedWinCents(),
                        bonusRes.isCompleted(),
                        bonusRes.grossPayoutCents(),
                        bonusRes.payoutCapReached(),
                        authBal,
                        bonusRes.pendingFeatures(),
                        bonusRes.activeBonus()
                    );
                }
                return bonusRes;
            })
        );

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.statusCode());
        if (result.cacheHit()) {
            builder.header("X-Cache-Lookup", "HIT");
        }
        return builder.body(result.body());
    }

    @PostMapping("/wallet/refill")
    public GameDtos.RefillResponse refill(
        @AuthenticationPrincipal AuthenticatedUser authUser,
        @RequestHeader(value = "X-Launch-Token", required = false) String launchToken
    ) {
        if (launchToken != null && !launchToken.isBlank() && providerWalletBridgeService.isOpsEnabled()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Demo refill is disabled during operator sessions");
        }
        return gameService.refillWallet(authUser.userObjectId());
    }

    private void syncLaunchWalletIfConfigured(AuthenticatedUser authUser, String launchToken, String partnerCode) {
        if (!providerWalletBridgeService.isOperationsLaunch(launchToken, partnerCode)) {
            return;
        }
        Long authBal = providerWalletBridgeService.fetchOperationsBalance(launchToken, partnerCode);
        if (authBal != null) {
            gameService.syncAuthoritativeBalance(authUser.userObjectId(), authBal);
        }
    }

    private Long settleLaunchWalletIfConfigured(
        AuthenticatedUser authUser,
        String launchToken,
        String partnerCode,
        String launchUserId,
        String launchGid,
        long betCents,
        long winCents,
        String gameType,
        String roundId,
        String tranSuffix
    ) {
        if (!providerWalletBridgeService.isOperationsLaunch(launchToken, partnerCode)) {
            return null;
        }
        String tranId = ProviderWalletBridgeService.buildTransactionId(launchGid, roundId, tranSuffix);
        Long authBal = providerWalletBridgeService.settleOperationsTransfer(
            launchToken,
            partnerCode,
            launchUserId,
            launchGid,
            betCents,
            winCents,
            gameType,
            1,
            roundId,
            tranId
        );
        if (authBal != null) {
            gameService.syncAuthoritativeBalance(authUser.userObjectId(), authBal);
        }
        return authBal;
    }

    private static String buildDeterministicRoundId(String userIdHex, String idempotencyKey) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((userIdHex + ":" + idempotencyKey).getBytes(StandardCharsets.UTF_8));
            return "rnd_" + HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return "rnd_" + Integer.toHexString((userIdHex + ":" + idempotencyKey).hashCode());
        }
    }

    @GetMapping("/history")
    public GameDtos.HistoryResponse history(
        @AuthenticationPrincipal AuthenticatedUser authUser,
        @RequestParam(defaultValue = "1") int page,
        @RequestParam(defaultValue = "10") int limit
    ) {
        return gameService.getHistory(authUser.userObjectId(), page, limit);
    }

    @GetMapping("/history/{roundId}")
    public Map<String, Object> roundDetail(
        @AuthenticationPrincipal AuthenticatedUser authUser,
        @PathVariable String roundId
    ) {
        return gameService.getRoundDetail(authUser.userObjectId(), roundId);
    }

    @GetMapping("/provider-config")
    public AdminDtos.PublicProviderConfigResponse getProviderConfig() {
        return providerWalletBridgeService.getActivePublicConfig();
    }

    @GetMapping("/provider/balance")
    public Map<String, Object> getProviderBalance(
        @RequestParam String sessionToken,
        @RequestParam(required = false) String providerCode
    ) {
        return providerWalletBridgeService.getBalance(sessionToken, providerCode);
    }

    @GetMapping("/provider/profile")
    public Map<String, Object> getProviderProfile(
        @RequestParam String sessionToken,
        @RequestParam(required = false) String providerCode
    ) {
        return providerWalletBridgeService.getPlayerProfile(sessionToken, providerCode);
    }

    @PostMapping("/launch/session")
    public Map<String, Object> registerLaunchSession(@RequestBody Map<String, Object> launchParams) {
        return providerWalletBridgeService.registerLaunchSession(launchParams);
    }

    @PostMapping("/launch/wallet/balance")
    public Map<String, Object> getOperationsWalletBalance(@RequestBody Map<String, Object> body) {
        String token = body.get("token") != null ? String.valueOf(body.get("token")) : "";
        String partnerCode = body.get("partnerCode") != null
            ? String.valueOf(body.get("partnerCode"))
            : (body.get("partner_code") != null ? String.valueOf(body.get("partner_code")) : "");
        if (token.isBlank() || partnerCode.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "token and partner_code are required");
        }
        Long balanceCents = providerWalletBridgeService.fetchOperationsBalance(token, partnerCode);
        return balanceCents != null
            ? Map.of("status", true, "authoritativeBalanceCents", balanceCents, "balance", balanceCents / 100.0)
            : Map.of("status", true);
    }

    @PostMapping("/launch/wallet/refund")
    public Map<String, Object> refundOperationsRound(@RequestBody Map<String, Object> body) {
        String token = body.get("token") != null ? String.valueOf(body.get("token")) : "";
        String partnerCode = body.get("partnerCode") != null
            ? String.valueOf(body.get("partnerCode"))
            : (body.get("partner_code") != null ? String.valueOf(body.get("partner_code")) : null);
        String gid = body.get("gid") != null ? String.valueOf(body.get("gid")) : null;
        long betCents = body.get("betCents") instanceof Number n ? n.longValue() : 0L;
        String roundId = body.get("roundId") != null ? String.valueOf(body.get("roundId")) : "";
        Long authBal = providerWalletBridgeService.refundOperationsTransfer(token, partnerCode, gid, betCents, roundId);
        return authBal != null
            ? Map.of("refunded", true, "authoritativeBalanceCents", authBal)
            : Map.of("refunded", true);
    }
}
