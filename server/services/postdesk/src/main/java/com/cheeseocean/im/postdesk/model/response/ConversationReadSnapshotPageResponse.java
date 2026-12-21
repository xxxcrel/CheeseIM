package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 分页查询会话读写水位快照 HTTP 响应。
 *
 * @author xxxcrel
 */
@Data
public class ConversationReadSnapshotPageResponse {

    private List<ConversationReadSnapshotResponse> items = new ArrayList<>();
    private String nextCursor;
    private boolean hasMore;
}
