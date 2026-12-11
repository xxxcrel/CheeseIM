package com.cheeseocean.im.postbox.entity;

import com.cheeseocean.im.common.api.enums.PushOutcomeType;
import lombok.Data;

import java.io.Serializable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 离线推送批次执行结果。
 * 记录按用户维度的成功/失败列表、错误文案与细粒度 {@link PushOutcomeType}，供编排层决策租约收敛、重试或转入 DLT。
 *
 * @author xxxcrel
 */
@Data
public class OfflinePushResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private boolean success;
    private String errorMessage;
    private List<String> successUsers;
    private List<String> failedUsers;
    private Map<String, String> userErrors;
    private Map<String, PushOutcomeType> userOutcomes;
    private Map<String, String> providerResults;
    private Long totalResponseTime;
    private PushResultType resultType;

    /**
     * 批次聚合结果类型（仅限 postbox 本地结果汇总，不跨进程持久化）。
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

    public static OfflinePushResult partial(
            List<String> successUsers,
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
