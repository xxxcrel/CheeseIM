package com.cheeseocean.im.postman.provider;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.postman.entity.PushMessage;

/**
 * 推送提供商服务接口
 * 定义推送提供商的通用接口，支持多种推送服务
 *
 * @author xxxcrel
 */
public interface PushProvider {

    /**
     * 发送推送消息
     *
     * @param pushMessage 推送消息
     * @return 推送结果
     */
    PushResult sendPush(PushMessage pushMessage);

    /**
     * 获取推送提供商名称
     *
     * @return 提供商名称
     */
    String getProviderName();

    /**
     * 检查是否支持指定平台
     *
     * @param platformType 平台类型
     * @return 是否支持
     */
    boolean supportsPlatform(PlatformType platformType);

    /**
     * 检查推送服务是否可用
     *
     * @return 是否可用
     */
    boolean isAvailable();

    /**
     * 厂商单次发送失败的本地处置分类（仅限 postman 进程内状态决策，不跨进程持久化）。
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

    /**
     * 推送结果类
     */
    class PushResult {
        private boolean            success;
        private String             errorMessage;
        private String             messageID;
        private Long               responseTime;
        private String             platformCode;
        private FailureDisposition failureDisposition;

        public PushResult() {
        }

        public PushResult(boolean success, String errorMessage, String platformCode) {
            this(success, errorMessage, platformCode,
                    success ? FailureDisposition.NONE : FailureDisposition.RETRYABLE);
        }

        public PushResult(boolean success,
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
            String message = prefix + (exception == null ? "unknown" : exception.getMessage());
            Throwable cursor = exception;
            while (cursor != null) {
                if (cursor instanceof java.net.SocketTimeoutException
                        || cursor instanceof java.util.concurrent.TimeoutException
                        || cursor instanceof InterruptedException) {
                    return ambiguousFailure(message, platformCode);
                }
                cursor = cursor.getCause();
            }
            return retryableFailure(message, platformCode);
        }

        // Getter and Setter methods
        public boolean isSuccess() {
            return success;
        }

        public void setSuccess(boolean success) {
            this.success = success;
            if (success) {
                this.failureDisposition = FailureDisposition.NONE;
            }
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public void setErrorMessage(String errorMessage) {
            this.errorMessage = errorMessage;
        }

        public String getMessageID() {
            return messageID;
        }

        public void setMessageID(String messageID) {
            this.messageID = messageID;
        }

        public Long getResponseTime() {
            return responseTime;
        }

        public void setResponseTime(Long responseTime) {
            this.responseTime = responseTime;
        }

        public String getPlatformCode() {
            return platformCode;
        }

        public void setPlatformCode(String platformCode) {
            this.platformCode = platformCode;
        }

        public FailureDisposition getFailureDisposition() {
            if (failureDisposition != null) {
                return failureDisposition;
            }
            return success ? FailureDisposition.NONE : FailureDisposition.RETRYABLE;
        }

        public void setFailureDisposition(FailureDisposition failureDisposition) {
            this.failureDisposition = failureDisposition;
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

        @Override
        public String toString() {
            return "PushResult{" +
                    "success=" + success +
                    ", errorMessage='" + errorMessage + '\'' +
                    ", messageID='" + messageID + '\'' +
                    ", responseTime=" + responseTime +
                    ", platformCode='" + platformCode + '\'' +
                    ", failureDisposition=" + failureDisposition +
                    '}';
        }
    }
}
