package com.cheeseocean.im.postdesk.auth;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.postdesk.exception.ApiAuthenticationException;
import com.cheeseocean.im.postdesk.exception.ApiAuthorizationException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * {@code /api/server/**} 业务后端 S2S 鉴权拦截器。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class ServerApiAuthInterceptor implements HandlerInterceptor {

    public static final String HEADER_SERVER_SECRET = "X-IM-Server-Secret";

    private final ServerApiProperties properties;

    @Override
    public boolean preHandle(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull Object handler) {
        String configuredSecret = properties == null ? null : properties.getSecret();
        if (!StringUtils.hasText(configuredSecret)) {
            throw new ApiAuthorizationException(ErrorCode.ACCESS_DENIED, "server api disabled");
        }
        String allowedIps = properties.getAllowedIps();
        if (StringUtils.hasText(allowedIps) && !isIpAllowed(request.getRemoteAddr(), allowedIps)) {
            throw new ApiAuthorizationException(ErrorCode.ACCESS_DENIED, "client ip not allowed");
        }
        String provided = request.getHeader(HEADER_SERVER_SECRET);
        if (!StringUtils.hasText(provided)) {
            throw new ApiAuthenticationException(ErrorCode.AUTHENTICATION_FAILED, "server secret missing");
        }
        if (!matchesAnySecret(provided.trim(), configuredSecret.trim(), properties.getPreviousSecret())) {
            throw new ApiAuthenticationException(ErrorCode.AUTHENTICATION_FAILED, "server secret invalid");
        }
        return true;
    }

    private static boolean matchesAnySecret(String provided, String primary, String previous) {
        if (constantTimeEquals(provided, primary)) {
            return true;
        }
        return StringUtils.hasText(previous) && constantTimeEquals(provided, previous.trim());
    }

    private static boolean constantTimeEquals(String left, String right) {
        return MessageDigest.isEqual(
                left.getBytes(StandardCharsets.UTF_8),
                right.getBytes(StandardCharsets.UTF_8));
    }

    static boolean isIpAllowed(String remoteAddr, String allowedCsv) {
        if (!StringUtils.hasText(remoteAddr)) {
            return false;
        }
        InetAddress client;
        try {
            client = InetAddress.getByName(remoteAddr.trim());
        } catch (Exception ignored) {
            return false;
        }
        for (String entry : allowedCsv.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (matchesIpOrCidr(client, trimmed)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesIpOrCidr(InetAddress client, String pattern) {
        try {
            int slash = pattern.indexOf('/');
            if (slash < 0) {
                return client.equals(InetAddress.getByName(pattern));
            }
            InetAddress network = InetAddress.getByName(pattern.substring(0, slash).trim());
            int prefixBits = Integer.parseInt(pattern.substring(slash + 1).trim());
            byte[] clientBytes = client.getAddress();
            byte[] networkBytes = network.getAddress();
            if (clientBytes.length != networkBytes.length) {
                return false;
            }
            int maxBits = clientBytes.length * 8;
            if (prefixBits < 0 || prefixBits > maxBits) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            int remBits = prefixBits % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (clientBytes[i] != networkBytes[i]) {
                    return false;
                }
            }
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (clientBytes[fullBytes] & mask) == (networkBytes[fullBytes] & mask);
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
