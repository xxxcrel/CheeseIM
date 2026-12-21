package com.cheeseocean.im.common.api.dto.conversation;

import lombok.Data;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 分页查询会话读写水位快照结果，支持显式 ID 列表与全会话游标推进。
 *
 * @author xxxcrel
 */
@Data
public class ConversationReadSnapshotPage implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 当前页会话读写快照映射（按排序顺序保留）。
     */
    private Map<String, ConversationReadSnapshot> snapshots = new LinkedHashMap<>();

    /**
     * 下一页续拉游标；{@code hasMore == false} 时为 {@code null}。
     */
    private String nextCursor;

    /**
     * 是否还有后续未返回会话页。
     */
    private boolean hasMore;
}
