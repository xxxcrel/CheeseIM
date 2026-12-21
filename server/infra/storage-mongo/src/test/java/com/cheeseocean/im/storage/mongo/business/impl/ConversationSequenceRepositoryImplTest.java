package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationSequenceDoc;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 Mongo {@link ConversationSequenceRepositoryImpl} 仅暴露只读诊断与 {@code minSeq} 管理语义。
 *
 * @author xxxcrel
 */
class ConversationSequenceRepositoryImplTest {

    @Test
    void repositoryContractShouldExposeReadOnlyAndMinSeqMethodsOnly() throws Exception {
        assertMethod(ConversationSequenceRepository.class, long.class, "getMaxSeq", String.class);
        assertMethod(ConversationSequenceRepository.class, Map.class, "getMaxSeqBatch", List.class);
        assertMethod(ConversationSequenceRepository.class, void.class, "setMinSeq", String.class, long.class);
        assertMethod(ConversationSequenceRepository.class, long.class, "getMinSeq", String.class);
        assertMethod(ConversationSequenceRepository.class, ConversationSequence.class, "find", String.class);

        assertThrows(NoSuchMethodException.class,
                () -> ConversationSequenceRepository.class.getMethod("allocate", String.class, long.class));
        assertThrows(NoSuchMethodException.class,
                () -> ConversationSequenceRepository.class.getMethod("setMaxSeq", String.class, long.class));
        assertThrows(NoSuchMethodException.class,
                () -> ConversationSequenceRepositoryImpl.class.getMethod("allocate", String.class, long.class));
        assertThrows(NoSuchMethodException.class,
                () -> ConversationSequenceRepositoryImpl.class.getMethod("setMaxSeq", String.class, long.class));
    }

    @Test
    void shouldReadMaxSeqBatchAndUpdateMinSeqWithLockVersionDefault() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        ConversationSequenceRepositoryImpl repository = new ConversationSequenceRepositoryImpl(mongoTemplate);

        ConversationSequenceDoc doc1 = new ConversationSequenceDoc();
        doc1.setId("s:u1:u2");
        doc1.setConversationId("s:u1:u2");
        doc1.setMaxSeq(42L);
        doc1.setMinSeq(10L);
        ConversationSequenceDoc doc2 = new ConversationSequenceDoc();
        doc2.setId("g:crew");
        doc2.setConversationId("g:crew");
        doc2.setMaxSeq(0L);
        when(mongoTemplate.findOne(any(Query.class), eq(ConversationSequenceDoc.class))).thenReturn(doc1);
        when(mongoTemplate.find(any(Query.class), eq(ConversationSequenceDoc.class))).thenReturn(List.of(doc1, doc2));

        assertThat(repository.getMaxSeq("s:u1:u2")).isEqualTo(42L);
        assertThat(repository.getMinSeq("s:u1:u2")).isEqualTo(10L);
        assertThat(repository.getMaxSeqBatch(List.of("s:u1:u2", "g:crew")))
                .containsExactly(Map.entry("s:u1:u2", 42L));

        repository.setMinSeq("s:u1:u2", 15L);
        ArgumentCaptor<Update> updateCaptor = ArgumentCaptor.forClass(Update.class);
        verify(mongoTemplate).upsert(any(Query.class), updateCaptor.capture(), eq(ConversationSequenceDoc.class));
        assertThat(updateCaptor.getValue().getUpdateObject().get("$set", org.bson.Document.class))
                .containsEntry("minSeq", 15L);
        assertThat(updateCaptor.getValue().getUpdateObject().get("$setOnInsert", org.bson.Document.class))
                .containsEntry("lockVersion", 0L);
    }

    private static void assertMethod(Class<?> type, Class<?> returnType, String name, Class<?>... parameterTypes)
            throws Exception {
        Method method = type.getMethod(name, parameterTypes);
        assertEquals(returnType, method.getReturnType(), () -> "Unexpected return type for " + name);
    }
}
