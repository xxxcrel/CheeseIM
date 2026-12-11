package com.cheeseocean.im.storage.history.mongo.document;

import com.cheeseocean.im.common.core.history.model.MessageSlot;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.Field;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mongo 历史消息块；collection、索引和稀疏 map 布局只属于 storage-history。
 *
 * @author xxxcrel
 */
@Data
@Document("message_block")
@CompoundIndexes({
        @CompoundIndex(name = "idx_message_block_conversation_block",
                def = "{'conversationId': 1, 'blockNo': -1}")
})
public class MessageBlockDoc {

    @Id
    private String id;
    private String conversationId;
    private Long blockNo;
    private Long startSeq;
    private Long endSeq;
    @Field("messages")
    private Map<String, MessageSlot> messageMap = new LinkedHashMap<>();
    private Instant createdAt;
    private Instant updatedAt;

    public List<MessageSlot> getMessages() {
        if (messageMap == null || messageMap.isEmpty()) {
            return new ArrayList<>();
        }
        int max = messageMap.keySet().stream()
                .filter(key -> key.matches("\\d+"))
                .mapToInt(Integer::parseInt)
                .max()
                .orElse(-1);
        List<MessageSlot> result = new ArrayList<>(Collections.nCopies(max + 1, null));
        messageMap.forEach((key, value) -> {
            if (key.matches("\\d+")) {
                result.set(Integer.parseInt(key), value);
            }
        });
        return result;
    }

    public void setMessages(List<MessageSlot> values) {
        messageMap = new LinkedHashMap<>();
        if (values == null) {
            return;
        }
        for (int index = 0; index < values.size(); index++) {
            if (values.get(index) != null) {
                messageMap.put(String.valueOf(index), values.get(index));
            }
        }
    }

    public void setMessageMap(Map<String, MessageSlot> value) {
        messageMap = value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(value);
    }
}
