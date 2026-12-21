package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IngressMessagePublisherTest {

    @Test
    void shouldPublishTimestampWithoutChangingFingerprint() throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        IngressMessagePublisher publisher = new IngressMessagePublisher(queue);
        Message message = new Message();
        message.setClientMsgId("client-1");
        message.setSenderId("u1");
        message.setReceiverId("u2");
        message.setChatType(ChatType.PRIVATE);
        String fingerprint = MessageSendFingerprint.payload(message);
        message.setGatewayRecvAtMs(123456789L);
        assertEquals(fingerprint, MessageSendFingerprint.payload(message));

        publisher.publish(message);
        when(queue.sendAsync(eq(TopicNames.INGRESS), eq("u1:u2"), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        publisher.publishAsync(message).join();

        ArgumentCaptor<byte[]> sync = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<byte[]> async = ArgumentCaptor.forClass(byte[].class);
        verify(queue).send(eq(TopicNames.INGRESS), eq("u1:u2"), sync.capture());
        verify(queue).sendAsync(eq(TopicNames.INGRESS), eq("u1:u2"), async.capture());
        assertEquals(123456789L, QueueMessageMapper.parse(sync.getValue()).getGatewayRecvAtMs());
        assertEquals(123456789L, QueueMessageMapper.parse(async.getValue()).getGatewayRecvAtMs());
    }
}
