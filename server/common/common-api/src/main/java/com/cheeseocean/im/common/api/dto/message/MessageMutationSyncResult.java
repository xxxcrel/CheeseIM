package com.cheeseocean.im.common.api.dto.message;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 撤回 mutation 的会话增量同步结果。
 *
 * @author xxxcrel
 */
@Data
public class MessageMutationSyncResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private boolean success;
    /** 拒绝时返回稳定非零 {@link ErrorCode} 数字码；成功为 0。 */
    private int errorCode;
    private List<MessageMutationResult> mutations = new ArrayList<>();
    private long nextCreatedAt;
    private String nextMutationId;
    private boolean hasMore;

    /**
     * 创建增量同步成功结果。
     */
    public static MessageMutationSyncResult succeeded(
            List<MessageMutationResult> mutations,
            long nextCreatedAt,
            String nextMutationId,
            boolean hasMore) {
        MessageMutationSyncResult result = new MessageMutationSyncResult();
        result.setSuccess(true);
        result.setErrorCode(ErrorCode.SUCCESS.getCode());
        result.setMutations(mutations == null ? new ArrayList<>() : new ArrayList<>(mutations));
        result.setNextCreatedAt(nextCreatedAt);
        result.setNextMutationId(nextMutationId);
        result.setHasMore(hasMore);
        return result;
    }

    /**
     * 创建类型化失败结果，仅接受非零 {@link ErrorCode}。
     */
    public static MessageMutationSyncResult rejected(ErrorCode errorCode) {
        if (errorCode == null || errorCode.getCode() == 0) {
            throw new IllegalArgumentException("MessageMutationSyncResult rejection requires a non-zero ErrorCode");
        }
        MessageMutationSyncResult result = new MessageMutationSyncResult();
        result.setSuccess(false);
        result.setErrorCode(errorCode.getCode());
        return result;
    }
}
