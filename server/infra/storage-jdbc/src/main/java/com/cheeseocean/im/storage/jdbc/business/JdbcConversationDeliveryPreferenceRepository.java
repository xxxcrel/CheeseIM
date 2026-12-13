package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImConversationDeliveryPreferenceRecord;
import org.jooq.DSLContext;
import org.jooq.Query;

import java.util.List;
import java.util.Objects;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONVERSATION_DELIVERY_PREFERENCE;

/**
 * {@link ConversationDeliveryPreferenceRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcConversationDeliveryPreferenceRepository implements ConversationDeliveryPreferenceRepository {

    private final DSLContext dsl;
    private final Query upsertTemplate;

    public JdbcConversationDeliveryPreferenceRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.upsertTemplate = JooqCrudSupport.buildUpsertTemplate(dsl, IM_CONVERSATION_DELIVERY_PREFERENCE);
    }

    @Override
    public void setReceiveOptions(List<String> ownerUserIds, String conversationId, int receiveOption) {
        ReceiveOption option = ReceiveOption.fromCode(receiveOption);
        List<String> normalized = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (normalized.isEmpty() || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        normalized.sort(String::compareTo);
        if (option == ReceiveOption.RECEIVE) {
            for (List<String> chunk : JdbcSqlSupport.chunked(normalized)) {
                dsl.deleteFrom(IM_CONVERSATION_DELIVERY_PREFERENCE)
                        .where(IM_CONVERSATION_DELIVERY_PREFERENCE.CONVERSATION_ID.eq(conversationId))
                        .and(IM_CONVERSATION_DELIVERY_PREFERENCE.OWNER_USER_ID.in(chunk))
                        .execute();
            }
            return;
        }
        long now = System.currentTimeMillis();
        List<ImConversationDeliveryPreferenceRecord> records = normalized.stream()
                .map(ownerUserId -> {
                    ImConversationDeliveryPreferenceRecord rec = new ImConversationDeliveryPreferenceRecord();
                    rec.setConversationId(conversationId);
                    rec.setOwnerUserId(ownerUserId);
                    rec.setReceiveOption(receiveOption);
                    rec.setUpdatedAt(now);
                    return rec;
                })
                .toList();
        JooqCrudSupport.upsertBatch(dsl, upsertTemplate, records);
    }

    @Override
    public void remove(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        dsl.deleteFrom(IM_CONVERSATION_DELIVERY_PREFERENCE)
                .where(IM_CONVERSATION_DELIVERY_PREFERENCE.CONVERSATION_ID.eq(conversationId))
                .and(IM_CONVERSATION_DELIVERY_PREFERENCE.OWNER_USER_ID.eq(ownerUserId))
                .execute();
    }

    @Override
    public List<String> findBlockedOwnerUserIds(String conversationId) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            return List.of();
        }
        return dsl.select(IM_CONVERSATION_DELIVERY_PREFERENCE.OWNER_USER_ID)
                .from(IM_CONVERSATION_DELIVERY_PREFERENCE)
                .where(IM_CONVERSATION_DELIVERY_PREFERENCE.CONVERSATION_ID.eq(conversationId))
                .and(IM_CONVERSATION_DELIVERY_PREFERENCE.RECEIVE_OPTION.eq(ReceiveOption.BLOCK.getCode()))
                .fetch(IM_CONVERSATION_DELIVERY_PREFERENCE.OWNER_USER_ID);
    }

    @Override
    public List<String> findOfflinePushSuppressedOwnerUserIds(String conversationId) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            return List.of();
        }
        return dsl.select(IM_CONVERSATION_DELIVERY_PREFERENCE.OWNER_USER_ID)
                .from(IM_CONVERSATION_DELIVERY_PREFERENCE)
                .where(IM_CONVERSATION_DELIVERY_PREFERENCE.CONVERSATION_ID.eq(conversationId))
                .and(IM_CONVERSATION_DELIVERY_PREFERENCE.RECEIVE_OPTION.in(
                        ReceiveOption.BLOCK.getCode(), ReceiveOption.DO_NOT_DISTURB.getCode()))
                .fetch(IM_CONVERSATION_DELIVERY_PREFERENCE.OWNER_USER_ID);
    }
}
