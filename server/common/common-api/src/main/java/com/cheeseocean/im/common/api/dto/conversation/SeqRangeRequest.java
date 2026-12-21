package com.cheeseocean.im.common.api.dto.conversation;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 单个会话的 seq 拉取区间。
 *
 * @author xxxcrel
 */
@Data
public class SeqRangeRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 会话 ID。
     */
    private String conversationId;
    /**
     * 拉取起始位点，包含。
     */
    private long beginSeq;
    /**
     * 拉取结束位点，包含。
     */
    private long endSeq;
    /**
     * 群成员可见版本区间集合；{@code null} 表示非群会话不做版本过滤，空列表表示无可见版本（fail-closed）。
     */
    private List<MemberVersionRange> visibleVersionRanges;
}
