package com.cheeseocean.im.postbox.provider;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.postbox.entity.PushMessage;
import lombok.Data;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

/**
 * 第三方离线推送通道接口（APNs / FCM / Huawei / Xiaomi / JPush）。
 *
 * @author xxxcrel
 */
public interface PushProvider {

    /** 向目标设备发送单条离线推送并返回厂商响应分类。 */
    PushResult sendPush(PushMessage pushMessage);

    /** 返回当前厂商通道名称。 */
    String getProviderName();

    /** 判断当前通道是否支持指定终端平台。 */
    boolean supportsPlatform(PlatformType platformType);

    /** 返回当前通道是否已完成配置并可发送。 */
    boolean isAvailable();

    /**
     * 厂商单次发送失败的本地处置分类（仅限 postbox 进程内状态决策，不跨进程持久化）。
     */
    enum FailureDisposition {
        NONE("成功"),
        RETRYABLE("可重试故障"),
        AMBIGUOUS("模糊发送结果"),
        TERMINAL("不可重试终态失败");

        private final String desc;

        FailureDisposition(String desc) {
            this.desc = desc;
        }

        public String getDesc() {
            return desc;
        }
    }

    /** 厂商单次离线推送调用结果。 */
    @Data
    class PushResult {
        private boolean success;
        private String errorMessage;
        private String messageID;
        private Long responseTime;
        private String platformCode;
        private FailureDisposition failureDisposition;

        public PushResult() {
        }

        public PushResult(boolean success, String errorMessage, String platformCode) {
            this(success, errorMessage, platformCode,
                    success ? FailureDisposition.NONE : FailureDisposition.RETRYABLE);
        }

        public PushResult(
                boolean success,
                String errorMessage,
                String platformCode,
                FailureDisposition failureDisposition) {
            this.success = success;
            this.errorMessage = errorMessage;
            this.platformCode = platformCode;
            this.failureDisposition = failureDisposition == null
                    ? (success ? FailureDisposition.NONE : FailureDisposition.RETRYABLE)
                    : failureDisposition;
        }

        public static PushResult success(String platformCode) {
            return new PushResult(true, null, platformCode, FailureDisposition.NONE);
        }

        public static PushResult success(String messageID, String platformCode) {
            PushResult result = new PushResult(true, null, platformCode, FailureDisposition.NONE);
            result.setMessageID(messageID);
            return result;
        }

        public static PushResult failure(String errorMessage, String platformCode) {
            return retryableFailure(errorMessage, platformCode);
        }

        public static PushResult retryableFailure(String errorMessage, String platformCode) {
            return new PushResult(false, errorMessage, platformCode, FailureDisposition.RETRYABLE);
        }

        public static PushResult ambiguousFailure(String errorMessage, String platformCode) {
            return new PushResult(false, errorMessage, platformCode, FailureDisposition.AMBIGUOUS);
        }

        public static PushResult terminalFailure(String errorMessage, String platformCode) {
            return new PushResult(false, errorMessage, platformCode, FailureDisposition.TERMINAL);
        }

        public static PushResult fromException(String prefix, Throwable exception, String platformCode) {
            String message = prefix + SafeLogSanitizer.exceptionSummary(exception);
            Throwable cursor = exception;
            while (cursor != null) {
                if (cursor instanceof SocketTimeoutException
                        || cursor instanceof TimeoutException
                        || cursor instanceof InterruptedException) {
                    return ambiguousFailure(message, platformCode);
                }
                cursor = cursor.getCause();
            }
            return retryableFailure(message, platformCode);
        }

        public void setSuccess(boolean success) {
            this.success = success;
            if (success) {
                this.failureDisposition = FailureDisposition.NONE;
            }
        }

        public FailureDisposition getFailureDisposition() {
            if (failureDisposition != null) {
                return failureDisposition;
            }
            return success ? FailureDisposition.NONE : FailureDisposition.RETRYABLE;
        }

        public boolean isRetryable() {
            return !success && getFailureDisposition() == FailureDisposition.RETRYABLE;
        }

        public boolean isAmbiguous() {
            return !success && getFailureDisposition() == FailureDisposition.AMBIGUOUS;
        }

        public boolean isTerminal() {
            return !success && getFailureDisposition() == FailureDisposition.TERMINAL;
        }
    }
}
