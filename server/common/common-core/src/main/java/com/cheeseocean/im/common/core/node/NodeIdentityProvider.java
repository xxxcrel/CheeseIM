package com.cheeseocean.im.common.core.node;

import com.cheeseocean.im.common.api.enums.OpsModuleEnum;

import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * 全服务统一的节点唯一身份提供器。
 *
 * <p>节点 ID 优先级：
 * <ol>
 *   <li>显式配置 {@code CHEESEIM_NODE_ID}（或兼容项 {@code cheeseim.postoffice.node-id}）</li>
 *   <li>未显式配置时，自动生成 {@code {sanitizedHostname}-{6位Base36随机熵}}，避免同机多实例冲突</li>
 * </ol>
 * 在 {@code cluster} 模式下，{@code postoffice} 仍强制要求显式配置稳定节点 ID。</p>
 *
 * @author xxxcrel
 */
public class NodeIdentityProvider {

    private static final char[] BASE36 = "0123456789abcdefghijklmnopqrstuvwxyz".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final NodeIdentity identity;

    public NodeIdentityProvider(
            String configuredNodeId,
            String legacyPostOfficeNodeId,
            String applicationName,
            String clusterId,
            String version,
            String gitSha,
            String activeProfiles,
            String runtimeMode) {
        OpsModuleEnum module = OpsModuleEnum.fromApplicationName(applicationName);
        String resolvedId = resolveNodeId(configuredNodeId, legacyPostOfficeNodeId, module, activeProfiles, runtimeMode);
        String resolvedClusterId = hasText(clusterId) ? clusterId.trim() : "default";
        String resolvedVersion = hasText(version) ? version.trim() : "dev";
        String resolvedGitSha = hasText(gitSha) ? gitSha.trim() : "unknown";
        this.identity = new NodeIdentity(
                resolvedId,
                module,
                resolvedClusterId,
                resolvedVersion,
                resolvedGitSha,
                System.currentTimeMillis());
    }

    public String getNodeId() {
        return identity.nodeId();
    }

    public NodeIdentity getIdentity() {
        return identity;
    }

    private static String resolveNodeId(
            String configuredNodeId,
            String legacyPostOfficeNodeId,
            OpsModuleEnum module,
            String activeProfiles,
            String runtimeMode) {
        if (hasText(configuredNodeId)) {
            return configuredNodeId.trim();
        }
        if (hasText(legacyPostOfficeNodeId)) {
            return legacyPostOfficeNodeId.trim();
        }
        boolean clusterMode = containsClusterProfile(activeProfiles)
                || "cluster".equalsIgnoreCase(trim(runtimeMode));
        if (clusterMode && module == OpsModuleEnum.POSTOFFICE) {
            throw new IllegalStateException(
                    "cluster 模式必须配置稳定的 CHEESEIM_NODE_ID（或 CHEESEIM_POSTOFFICE_NODE_ID）");
        }
        return sanitizeHostname(resolveLocalHostname()) + "-" + randomBase36(6);
    }

    private static String resolveLocalHostname() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (hasText(host)) {
                return host;
            }
        } catch (Exception ignored) {
            // 回退到环境变量或默认主机名
        }
        String envHost = System.getenv("HOSTNAME");
        return hasText(envHost) ? envHost : "node";
    }

    static String sanitizeHostname(String raw) {
        String cleaned = trim(raw).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "-");
        cleaned = cleaned.replaceAll("-{2,}", "-").replaceAll("^-+|-+$", "");
        if (cleaned.isEmpty()) {
            return "node";
        }
        return cleaned.length() > 32 ? cleaned.substring(0, 32) : cleaned;
    }

    private static String randomBase36(int length) {
        char[] chars = new char[length];
        for (int i = 0; i < length; i++) {
            chars[i] = BASE36[RANDOM.nextInt(BASE36.length)];
        }
        return new String(chars);
    }

    private static boolean containsClusterProfile(String activeProfiles) {
        if (!hasText(activeProfiles)) {
            return false;
        }
        for (String profile : activeProfiles.split(",")) {
            if ("cluster".equalsIgnoreCase(profile.trim())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
