package com.cheeseocean.im.postdesk.facade;

import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.dto.user.RegisterUserRequest;
import com.cheeseocean.im.common.api.dto.user.UpdateUserInfoRequest;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.common.core.auth.ImTokenService;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import com.cheeseocean.im.postdesk.exception.ApiAuthenticationException;
import com.cheeseocean.im.postdesk.exception.ApiAuthorizationException;
import com.cheeseocean.im.postdesk.model.UserBotStatusEnum;
import com.cheeseocean.im.postdesk.model.request.CreateBotRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateBotRequest;
import com.cheeseocean.im.postdesk.model.response.BotResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户自助托管 Agent Bot 编排门面。
 *
 * <p>复用既有 {@link UserInfoService}、{@link ImTokenService} 与在线路由查询，
 * 通过归属前缀 {@code bot_<ownerHash>_<rand>} 与 {@code User.ex} 结构化元信息维护所有权与状态，
 * 不新增存储表与消息热路径依赖。</p>
 *
 * @author xxxcrel
 */
@Service
public class BotFacade {

    private static final String BOT_KIND = "user_bot";
    private static final int MAX_ACTIVE_BOTS_PER_USER = 10;
    private static final int LIST_SCAN_LIMIT = 50;
    private static final long DEFAULT_BOT_TOKEN_TTL_SECONDS = 30L * 24L * 3600L;
    private static final long MAX_BOT_TOKEN_TTL_SECONDS = 90L * 24L * 3600L;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Set<String> ALLOWED_ICON_PRESETS = Set.of(
            "agent", "claude", "codex", "orca", "ci",
            "github", "gitlab", "gitea", "jenkins", "argocd",
            "docker", "prometheus", "generic");

    private final UserInfoService userInfoService;
    private final UserSecurityService userSecurityService;
    private final KickoffCommandService kickoffCommandService;
    private final OnlineRouteQueryService onlineRouteQueryService;
    private final ImTokenService imTokenService;
    private final TokenRevocationStore tokenRevocationStore;
    private final ObjectMapper objectMapper;

    public BotFacade(
            UserInfoService userInfoService,
            UserSecurityService userSecurityService,
            KickoffCommandService kickoffCommandService,
            ObjectProvider<OnlineRouteQueryService> onlineRouteQueryServiceProvider,
            ImTokenService imTokenService,
            ObjectProvider<TokenRevocationStore> tokenRevocationStoreProvider,
            ObjectMapper objectMapper) {
        this.userInfoService = userInfoService;
        this.userSecurityService = userSecurityService;
        this.kickoffCommandService = kickoffCommandService;
        this.onlineRouteQueryService = onlineRouteQueryServiceProvider.getIfAvailable();
        this.imTokenService = imTokenService;
        this.tokenRevocationStore = tokenRevocationStoreProvider.getIfAvailable();
        this.objectMapper = objectMapper;
    }

    /** 查询当前用户拥有的所有未吊销 Bot 列表（附带实时在线状态）。 */
    public List<BotResponse> listMyBots(SessionPrincipal session) {
        String ownerUserId = requireOwnerUserId(session);
        String prefix = ownerBotPrefix(ownerUserId);
        List<User> candidates = userInfoService.pageQueryUsers(1, LIST_SCAN_LIMIT, prefix);
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<BotResponse> result = new ArrayList<>();
        for (User user : candidates) {
            if (user == null || user.getUserId() == null || !user.getUserId().startsWith(prefix)) {
                continue;
            }
            BotMeta meta = parseMeta(user.getEx());
            if (meta == null || !ownerUserId.equals(meta.ownerUserId())) {
                continue;
            }
            if (meta.status() == UserBotStatusEnum.REVOKED) {
                continue;
            }
            result.add(toResponse(user, meta, isBotOnline(user.getUserId()), null));
        }
        return result;
    }

    /** 为当前用户创建个人 Agent Bot 并一次性签发专属 IM Token。 */
    public BotResponse createBot(SessionPrincipal session, CreateBotRequest request) {
        String ownerUserId = requireOwnerUserId(session);
        if (request == null || request.getDisplayName() == null || request.getDisplayName().isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<BotResponse> existing = listMyBots(session);
        if (existing.size() >= MAX_ACTIVE_BOTS_PER_USER) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "单个账号最多创建 10 个活跃 Bot");
        }

        String displayName = request.getDisplayName().trim();
        String iconPreset = normalizeIconPreset(request.getIconPreset());
        long now = System.currentTimeMillis();
        String botUserId = ownerBotPrefix(ownerUserId) + randomHex(4);
        BotMeta meta = new BotMeta(ownerUserId, iconPreset, UserBotStatusEnum.ACTIVE, now);

        RegisterUserRequest register = new RegisterUserRequest();
        register.setUserId(botUserId);
        register.setNickname(displayName);
        register.setFaceUrl("");
        register.setEx(serializeMeta(meta));
        register.setAppManagerLevel(0);
        userInfoService.registerUsers(List.of(register));

        long ttl = resolveTtlSeconds(request.getTtlSeconds());
        ImTokenService.IssuedToken issued = imTokenService.issue(
                botUserId,
                "bot-" + botUserId,
                PlatformType.CLI.getCode(),
                ttl);

        User created = new User();
        created.setUserId(botUserId);
        created.setNickname(displayName);
        created.setCreateTime(now);
        return toResponse(created, meta, false, issued);
    }

    /** 更新个人 Bot 昵称、图标预设或活跃/暂停状态。 */
    public BotResponse updateBot(SessionPrincipal session, String botUserId, UpdateBotRequest request) {
        String ownerUserId = requireOwnerUserId(session);
        OwnedBot owned = requireOwnedBot(ownerUserId, botUserId);
        if (request == null
                || (request.getDisplayName() == null && request.getIconPreset() == null && request.getStatus() == null)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }

        String nextName = owned.user().getNickname();
        if (request.getDisplayName() != null) {
            String trimmed = request.getDisplayName().trim();
            if (trimmed.isEmpty()) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
            nextName = trimmed;
        }
        String nextIcon = request.getIconPreset() != null
                ? normalizeIconPreset(request.getIconPreset())
                : owned.meta().iconPreset();
        UserBotStatusEnum nextStatus = owned.meta().status();
        if (request.getStatus() != null) {
            UserBotStatusEnum parsed = UserBotStatusEnum.fromDesc(request.getStatus());
            if (parsed == null || parsed == UserBotStatusEnum.REVOKED) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
            nextStatus = parsed;
        }

        BotMeta nextMeta = new BotMeta(ownerUserId, nextIcon, nextStatus, owned.meta().createdAt());
        UpdateUserInfoRequest update = new UpdateUserInfoRequest();
        update.setNickname(nextName);
        update.setEx(serializeMeta(nextMeta));
        userInfoService.updateUserInfo(owned.user().getUserId(), update);

        owned.user().setNickname(nextName);
        return toResponse(owned.user(), nextMeta, isBotOnline(owned.user().getUserId()), null);
    }

    /** 轮换个人 Bot 凭证：撤销历史 Token、踢下线旧连接并签发新 Token。 */
    public BotResponse rotateBotToken(SessionPrincipal session, String botUserId, Long ttlSeconds) {
        String ownerUserId = requireOwnerUserId(session);
        OwnedBot owned = requireOwnedBot(ownerUserId, botUserId);
        String targetBotId = owned.user().getUserId();

        long now = System.currentTimeMillis();
        UserSecurityState state = userSecurityService.revokeAllBefore(targetBotId, now);
        if (tokenRevocationStore != null && state != null) {
            tokenRevocationStore.revokeAllBefore(targetBotId, state.getRevokedBeforeMs());
        }
        kickoffCommandService.kickoffByUser(KickoffCommand.forUser(targetBotId, "BOT_TOKEN_ROTATED"));

        long ttl = resolveTtlSeconds(ttlSeconds);
        ImTokenService.IssuedToken issued = imTokenService.issue(
                targetBotId,
                "bot-" + targetBotId,
                PlatformType.CLI.getCode(),
                ttl);
        return toResponse(owned.user(), owned.meta(), false, issued);
    }

    /** 永久吊销并下线个人 Bot。 */
    public void deleteBot(SessionPrincipal session, String botUserId) {
        String ownerUserId = requireOwnerUserId(session);
        OwnedBot owned = requireOwnedBot(ownerUserId, botUserId);
        String targetBotId = owned.user().getUserId();

        BotMeta revokedMeta = new BotMeta(
                ownerUserId,
                owned.meta().iconPreset(),
                UserBotStatusEnum.REVOKED,
                owned.meta().createdAt());
        UpdateUserInfoRequest update = new UpdateUserInfoRequest();
        update.setEx(serializeMeta(revokedMeta));
        userInfoService.updateUserInfo(targetBotId, update);

        UserSecurityState state = userSecurityService.setBanned(targetBotId, true);
        if (tokenRevocationStore != null && state != null) {
            tokenRevocationStore.setBanned(targetBotId, true, state.getRevokedBeforeMs());
        }
        kickoffCommandService.kickoffByUser(KickoffCommand.forUser(targetBotId, "BOT_REVOKED"));
    }

    private OwnedBot requireOwnedBot(String ownerUserId, String botUserId) {
        if (botUserId == null || botUserId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        String cleanBotId = botUserId.trim();
        if (!cleanBotId.startsWith(ownerBotPrefix(ownerUserId))) {
            throw new ApiAuthorizationException(ErrorCode.ACCESS_DENIED, "bot ownership denied");
        }
        User user = userInfoService.getUserInfo(cleanBotId);
        if (user == null) {
            throw new BusinessException(ErrorCode.USER_NOT_FOUND);
        }
        BotMeta meta = parseMeta(user.getEx());
        if (meta == null || !ownerUserId.equals(meta.ownerUserId())) {
            throw new ApiAuthorizationException(ErrorCode.ACCESS_DENIED, "bot ownership denied");
        }
        if (meta.status() == UserBotStatusEnum.REVOKED) {
            throw new BusinessException(ErrorCode.USER_NOT_FOUND);
        }
        return new OwnedBot(user, meta);
    }

    private boolean isBotOnline(String botUserId) {
        if (onlineRouteQueryService == null) {
            return false;
        }
        try {
            List<RouteSnapshot> routes = onlineRouteQueryService.findByUser(botUserId);
            return routes != null && !routes.isEmpty();
        } catch (Exception ignored) {
            return false;
        }
    }

    private BotResponse toResponse(
            User user,
            BotMeta meta,
            boolean online,
            ImTokenService.IssuedToken issued) {
        BotResponse resp = new BotResponse();
        resp.setBotUserId(user.getUserId());
        resp.setDisplayName(user.getNickname() == null || user.getNickname().isBlank()
                ? user.getUserId()
                : user.getNickname());
        resp.setIconPreset(meta.iconPreset());
        resp.setOwnerUserId(meta.ownerUserId());
        resp.setStatus(meta.status().getDesc());
        resp.setOnline(online);
        resp.setCreatedAt(meta.createdAt() > 0L ? meta.createdAt() : user.getCreateTime());
        if (issued != null) {
            resp.setToken(issued.token());
            resp.setIssuedAt(issued.issuedAtMs());
            resp.setExpiresAt(issued.expiresAtMs());
        }
        return resp;
    }

    private String requireOwnerUserId(SessionPrincipal session) {
        if (session == null || session.getUserId() == null || session.getUserId().isBlank()) {
            throw new ApiAuthenticationException(ErrorCode.TOKEN_INVALID, "session invalid");
        }
        return session.getUserId().trim();
    }

    private String normalizeIconPreset(String raw) {
        if (raw == null || raw.isBlank()) {
            return "agent";
        }
        String normalized = raw.trim().toLowerCase();
        return ALLOWED_ICON_PRESETS.contains(normalized) ? normalized : "agent";
    }

    private long resolveTtlSeconds(Long requested) {
        if (requested == null || requested <= 0L) {
            return DEFAULT_BOT_TOKEN_TTL_SECONDS;
        }
        return Math.min(requested, MAX_BOT_TOKEN_TTL_SECONDS);
    }

    private String serializeMeta(BotMeta meta) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("kind", BOT_KIND);
        map.put("ownerUserId", meta.ownerUserId());
        map.put("iconPreset", meta.iconPreset());
        map.put("statusCode", meta.status().getCode());
        map.put("createdAt", meta.createdAt());
        try {
            return objectMapper.writeValueAsString(map);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private BotMeta parseMeta(String ex) {
        if (ex == null || ex.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(ex);
            if (!BOT_KIND.equals(node.path("kind").asText(""))) {
                return null;
            }
            String owner = node.path("ownerUserId").asText("");
            if (owner.isBlank()) {
                return null;
            }
            String preset = normalizeIconPreset(node.path("iconPreset").asText("agent"));
            UserBotStatusEnum status = UserBotStatusEnum.fromCode(node.path("statusCode").asInt(1));
            long createdAt = node.path("createdAt").asLong(0L);
            return new BotMeta(owner, preset, status, createdAt);
        } catch (Exception ignored) {
            return null;
        }
    }

    static String ownerBotPrefix(String ownerUserId) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(ownerUserId.getBytes(StandardCharsets.UTF_8));
            String hash = HexFormat.of().formatHex(digest).substring(0, 8);
            return "bot_" + hash + "_";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String randomHex(int nBytes) {
        byte[] buf = new byte[nBytes];
        SECURE_RANDOM.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }

    private record BotMeta(
            String ownerUserId,
            String iconPreset,
            UserBotStatusEnum status,
            long createdAt) {
    }

    private record OwnedBot(User user, BotMeta meta) {
    }
}
