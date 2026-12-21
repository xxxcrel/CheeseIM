package com.cheeseocean.im.storage.jdbc.jooq;

import com.cheeseocean.im.storage.jdbc.business.JooqCrudSupport;
import com.cheeseocean.im.storage.jdbc.business.JooqSupport;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.Record3;
import org.jooq.Row3;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONVERSATION_SEQUENCE;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_FRIENDSHIP;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_GROUP;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_GROUP_MEMBER_EPOCH;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_MESSAGE_HISTORY;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_MESSAGE_ID_MAPPING;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER_CONVERSATION;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER_CONVERSATION_SYNC_POINT;
import static org.assertj.core.api.Assertions.assertThat;

class JooqSqlRenderingTest {

    private static DSLContext dsl(SQLDialect dialect) {
        return DSL.using(dialect, StorageJdbcDataSourceFactory.createJooqSettings(10));
    }

    @Test
    void shouldRenderNativePostgresAndMysqlPrimitivesWithoutSchemaPrefixOrInsertIgnore() {
        DSLContext pg = dsl(SQLDialect.POSTGRES);
        DSLContext mysql = dsl(SQLDialect.MYSQL);
        DSLContext h2 = dsl(SQLDialect.H2);

        Query pgInsertIgnore = JooqSupport.insertIgnore(
                pg,
                pg.insertInto(
                                IM_MESSAGE_HISTORY,
                                IM_MESSAGE_HISTORY.CONVERSATION_ID,
                                IM_MESSAGE_HISTORY.SEQ,
                                IM_MESSAGE_HISTORY.CLIENT_MSG_ID,
                                IM_MESSAGE_HISTORY.SERVER_MSG_ID)
                        .values((String) null, null, null, null),
                IM_MESSAGE_HISTORY.CONVERSATION_ID);
        assertThat(pg.render(pgInsertIgnore))
                .doesNotContain("public.")
                .containsIgnoringCase("on conflict do nothing");

        Query mysqlInsertIgnore = JooqSupport.insertIgnore(
                mysql,
                mysql.insertInto(
                                IM_MESSAGE_HISTORY,
                                IM_MESSAGE_HISTORY.CONVERSATION_ID,
                                IM_MESSAGE_HISTORY.SEQ,
                                IM_MESSAGE_HISTORY.CLIENT_MSG_ID,
                                IM_MESSAGE_HISTORY.SERVER_MSG_ID)
                        .values((String) null, null, null, null),
                IM_MESSAGE_HISTORY.CONVERSATION_ID);
        assertThat(mysql.render(mysqlInsertIgnore))
                .doesNotContainIgnoringCase("insert ignore")
                .containsIgnoringCase("on duplicate key update");

        String pgMonotonic = pg.render(
                pg.insertInto(
                                IM_USER_CONVERSATION_SYNC_POINT,
                                IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                                IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ)
                        .values((String) null, null, null, null, null)
                        .onConflict(
                                IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                        .doUpdate()
                        .set(
                                IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                DSL.greatest(
                                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                        DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ))));
        assertThat(pgMonotonic)
                .containsIgnoringCase("on conflict")
                .containsIgnoringCase("greatest")
                .containsIgnoringCase("excluded.read_seq");

        String mysqlMonotonic = mysql.render(
                mysql.insertInto(
                                IM_USER_CONVERSATION_SYNC_POINT,
                                IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                                IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ)
                        .values((String) null, null, null, null, null)
                        .onConflict(
                                IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                        .doUpdate()
                        .set(
                                IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                DSL.greatest(
                                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                        DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ))));
        assertThat(mysqlMonotonic)
                .containsIgnoringCase("on duplicate key update")
                .containsIgnoringCase("greatest");

        String h2Monotonic = h2.render(
                h2.insertInto(
                                IM_USER_CONVERSATION_SYNC_POINT,
                                IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                                IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ)
                        .values((String) null, null, null, null, null)
                        .onConflict(
                                IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                                IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                        .doUpdate()
                        .set(
                                IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                DSL.greatest(
                                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                        DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ))));
        assertThat(h2Monotonic)
                .containsIgnoringCase("merge into")
                .containsIgnoringCase("greatest");

        String pgSeqLock = pg.render(
                pg.select(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID, IM_CONVERSATION_SEQUENCE.MAX_SEQ)
                        .from(IM_CONVERSATION_SEQUENCE)
                        .where(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID.in("s:u1:u2", "g:crew"))
                        .orderBy(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID.asc())
                        .forUpdate());
        assertThat(pgSeqLock)
                .containsIgnoringCase("order by im_conversation_sequence.conversation_id asc")
                .containsIgnoringCase("for update");

        @SuppressWarnings("unchecked")
        Row3<String, String, String>[] rows = new Row3[] {
                DSL.row("s:u1:u2", "u1", "c1"),
                DSL.row("g:crew", "u2", "c2")
        };
        Table<Record3<String, String, String>> keysTable = DSL.values(rows)
                .as("k", "conversation_id", "sender_id", "client_msg_id");
        String pgValuesJoin = pg.render(
                pg.select(IM_MESSAGE_ID_MAPPING.fields())
                        .from(IM_MESSAGE_ID_MAPPING)
                        .join(keysTable)
                        .on(IM_MESSAGE_ID_MAPPING.CONVERSATION_ID.eq(keysTable.field("conversation_id", String.class))
                                .and(IM_MESSAGE_ID_MAPPING.SENDER_ID.eq(keysTable.field("sender_id", String.class)))
                                .and(IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID.eq(keysTable.field("client_msg_id", String.class)))));
        assertThat(pgValuesJoin)
                .containsIgnoringCase("values (?, ?, ?)")
                .containsIgnoringCase("im_message_id_mapping.payload_fingerprint");

        String tupleSql = pg.render(
                pg.selectFrom(IM_GROUP_MEMBER_EPOCH)
                        .where(IM_GROUP_MEMBER_EPOCH.GROUP_ID.eq("g1"))
                        .and(DSL.row(
                                        IM_GROUP_MEMBER_EPOCH.JOINED_VERSION,
                                        IM_GROUP_MEMBER_EPOCH.USER_ID,
                                        IM_GROUP_MEMBER_EPOCH.EPOCH_ID)
                                .gt(1L, "u1", "e1"))
                        .forUpdate()
                        .skipLocked());
        assertThat(tupleSql)
                .containsIgnoringCase("(im_group_member_epoch.joined_version, im_group_member_epoch.user_id, im_group_member_epoch.epoch_id) > (?, ?, ?)")
                .containsIgnoringCase("for update skip locked");
    }

    @Test
    void crudSupportShouldDeriveCompositeKeysAndExcludeImmutableColumnsAcrossDialects() {
        DSLContext pg = dsl(SQLDialect.POSTGRES);
        DSLContext mysql = dsl(SQLDialect.MYSQL);

        String pgGroupUpsert = pg.render(JooqCrudSupport.buildUpsertTemplate(
                pg, IM_GROUP, IM_GROUP.CREATE_TIME, IM_GROUP.MEMBERSHIP_VERSION));
        assertThat(pgGroupUpsert)
                .containsIgnoringCase("on conflict (group_id) do update set")
                .containsIgnoringCase("group_name = excluded.group_name")
                .doesNotContainIgnoringCase("create_time = excluded.create_time")
                .doesNotContainIgnoringCase("membership_version = excluded.membership_version");

        String mysqlFriendUpsert = mysql.render(JooqCrudSupport.buildUpsertTemplate(
                mysql, IM_FRIENDSHIP, IM_FRIENDSHIP.CREATED_AT));
        assertThat(mysqlFriendUpsert)
                .containsIgnoringCase("on duplicate key update")
                .containsIgnoringCase("im_friendship.remark = excluded.remark")
                .doesNotContainIgnoringCase("created_at = excluded.created_at");

        String pgReturningInsert = pg.render(
                pg.insertInto(
                                IM_USER_CONVERSATION,
                                IM_USER_CONVERSATION.OWNER_USER_ID,
                                IM_USER_CONVERSATION.CONVERSATION_ID)
                        .values("u1", "s:u1:u2")
                        .values("u2", "s:u1:u2")
                        .onConflict(
                                IM_USER_CONVERSATION.OWNER_USER_ID,
                                IM_USER_CONVERSATION.CONVERSATION_ID)
                        .doNothing()
                        .returningResult(
                                IM_USER_CONVERSATION.OWNER_USER_ID,
                                IM_USER_CONVERSATION.CONVERSATION_ID));
        assertThat(pgReturningInsert)
                .containsIgnoringCase("on conflict (owner_user_id, conversation_id) do nothing")
                .containsIgnoringCase("returning");
    }
}
