package com.cheeseocean.im.postman.entity;

import com.cheeseocean.im.common.api.enums.PushOutcomeType;

import java.io.Serializable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 离线推送结果类。
 *
 * <p>保留原有按用户成功/失败列表与错误文案，同时记录每个用户的细粒度 {@link PushOutcomeType}
 * 以便编排层决定租约收敛、重试或进入终态/DLT。</p>
 */
public class OfflinePushResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private boolean                      success;
    private String                       errorMessage;
    private List<String>                 successUsers;
    private List<String>                 failedUsers;
    private Map<String, String>          userErrors;
    private Map<String, PushOutcomeType> userOutcomes;
    private Map<String, String>          providerResults;
    private Long                         totalResponseTime;
    private PushResultType               resultType;

    /**
     * 批次聚合结果类型（仅限 postman 本地结果汇总，不跨进程持久化）。
     */
    public enum PushResultType {
        SUCCESS,
        FAILURE,
        PARTIAL
    }

    public OfflinePushResult() {
    }

    public OfflinePushResult(boolean success, String errorMessage) {
        this.success = success;
        this.errorMessage = errorMessage;
        this.resultType = success ? PushResultType.SUCCESS : PushResultType.FAILURE;
    }

    public static OfflinePushResult success(List<String> successUsers) {
        OfflinePushResult result = new OfflinePushResult();
        result.success = true;
        result.successUsers = successUsers;
        result.resultType = PushResultType.SUCCESS;
        if (successUsers != null && !successUsers.isEmpty()) {
            Map<String, PushOutcomeType> outcomes = new HashMap<>();
            for (String userId : successUsers) {
                outcomes.put(userId, PushOutcomeType.SUCCEEDED);
            }
            result.userOutcomes = outcomes;
        }
        return result;
    }

    public static OfflinePushResult failure(String errorMessage) {
        OfflinePushResult result = new OfflinePushResult();
        result.success = false;
        result.errorMessage = errorMessage;
        result.resultType = PushResultType.FAILURE;
        return result;
    }

    public static OfflinePushResult failure(String userId, PushOutcomeType outcome, String errorMessage) {
        OfflinePushResult result = failure(errorMessage);
        result.failedUsers = userId == null ? List.of() : List.of(userId);
        if (userId != null) {
            result.userErrors = errorMessage == null ? Map.of() : Map.of(userId, errorMessage);
            result.userOutcomes = Map.of(userId, outcome == null ? PushOutcomeType.RETRYABLE_FAILED : outcome);
        }
        return result;
    }

    public static OfflinePushResult partial(List<String> successUsers,
                                            List<String> failedUsers,
                                            Map<String, String> userErrors) {
        OfflinePushResult result = new OfflinePushResult();
        result.success = successUsers != null && !successUsers.isEmpty();
        result.successUsers = successUsers;
        result.failedUsers = failedUsers;
        result.userErrors = userErrors;
        result.resultType = PushResultType.PARTIAL;
        if (!result.success && userErrors != null && !userErrors.isEmpty()) {
            result.errorMessage = userErrors.values().iterator().next();
        }
        return result;
    }

    public PushOutcomeType outcomeFor(String userId) {
        if (userOutcomes != null && userId != null && userOutcomes.containsKey(userId)) {
            return userOutcomes.get(userId);
        }
        if (success) {
            return PushOutcomeType.SUCCEEDED;
        }
        return PushOutcomeType.RETRYABLE_FAILED;
    }

    public String errorFor(String userId) {
        if (userErrors != null && userId != null && userErrors.containsKey(userId)) {
            return userErrors.get(userId);
        }
        return errorMessage;
    }

    public boolean isSuccess() {
        return success;
    }

    public void setSuccess(boolean success) {
        this.success = success;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public List<String> getSuccessUsers() {
        return successUsers;
    }

    public void setSuccessUsers(List<String> successUsers) {
        this.successUsers = successUsers;
    }

    public List<String> getFailedUsers() {
        return failedUsers;
    }

    public void setFailedUsers(List<String> failedUsers) {
        this.failedUsers = failedUsers;
    }

    public Map<String, String> getUserErrors() {
        return userErrors;
    }

    public void setUserErrors(Map<String, String> userErrors) {
        this.userErrors = userErrors;
    }

    public Map<String, PushOutcomeType> getUserOutcomes() {
        return userOutcomes;
    }

    public void setUserOutcomes(Map<String, PushOutcomeType> userOutcomes) {
        this.userOutcomes = userOutcomes;
    }

    public Map<String, String> getProviderResults() {
        return providerResults;
    }

    public void setProviderResults(Map<String, String> providerResults) {
        this.providerResults = providerResults;
    }

    public Long getTotalResponseTime() {
        return totalResponseTime;
    }

    public void setTotalResponseTime(Long totalResponseTime) {
        this.totalResponseTime = totalResponseTime;
    }

    public PushResultType getResultType() {
        return resultType;
    }

    public void setResultType(PushResultType resultType) {
        this.resultType = resultType;
    }

    @Override
    public String toString() {
        return "OfflinePushResult{" +
                "success=" + success +
                ", errorMessage='" + errorMessage + '\'' +
                ", successUsers=" + (successUsers != null ? successUsers.size() : 0) +
                ", failedUsers=" + (failedUsers != null ? failedUsers.size() : 0) +
                ", resultType=" + resultType +
                ", totalResponseTime=" + totalResponseTime +
                '}';
    }
}
