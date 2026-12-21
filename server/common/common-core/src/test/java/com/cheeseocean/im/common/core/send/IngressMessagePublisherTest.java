package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IngressMessagePublisherTest {

    @Test
    void shouldPublishTimestampAndFingerprintWithoutChangingPayload() throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        IngressMessagePublisher publisher = new IngressMessagePublisher(queue);
        Message message = new Message();
        message.setClientMsgId("client-1");
        message.setSenderId("u1");
        message.setReceiverId("u2");
        message.setChatType(ChatType.PRIVATE);
        String fingerprint = MessageSendFingerprint.payload(message);
        message.setPayloadFingerprint(fingerprint);
        message.setGatewayRecvAtMs(123456789L);
        assertEquals(fingerprint, MessageSendFingerprint.payload(message));

        publisher.publish(message);
        when(queue.sendAsync(eq(TopicNames.INGRESS), eq("s:u1:u2"), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        publisher.publishAsync(message).join();

        ArgumentCaptor<byte[]> sync = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<byte[]> async = ArgumentCaptor.forClass(byte[].class);
        verify(queue).send(eq(TopicNames.INGRESS), eq("s:u1:u2"), sync.capture());
        verify(queue).sendAsync(eq(TopicNames.INGRESS), eq("s:u1:u2"), async.capture());
        Message decodedSync = QueueMessageMapper.parse(sync.getValue());
        Message decodedAsync = QueueMessageMapper.parse(async.getValue());
        assertEquals(123456789L, decodedSync.getGatewayRecvAtMs());
        assertEquals(123456789L, decodedAsync.getGatewayRecvAtMs());
        assertEquals(fingerprint, decodedSync.getPayloadFingerprint());
        assertEquals(fingerprint, decodedAsync.getPayloadFingerprint());
    }

    @Test
    void shouldRouteSyncAndAsyncByCanonicalPersistentPartitionKey() {
        QueueAdapter queue = mock(QueueAdapter.class);
        when(queue.sendAsync(eq(TopicNames.INGRESS), anyString(), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        IngressMessagePublisher publisher = new IngressMessagePublisher(queue);

        Message privateForward = new Message();
        privateForward.setChatType(ChatType.PRIVATE);
        privateForward.setSenderId("u1");
        privateForward.setReceiverId("u2");

        Message privateReverse = new Message();
        privateReverse.setChatType(ChatType.PRIVATE);
        privateReverse.setSenderId("u2");
        privateReverse.setReceiverId("u1");

        Message group = new Message();
        group.setChatType(ChatType.GROUP);
        group.setSenderId("u1");
        group.setGroupId("g9");

        Message notifySenderA = new Message();
        notifySenderA.setChatType(ChatType.NOTIFICATION);
        notifySenderA.setSenderId("u1");
        notifySenderA.setReceiverId("u2");

        Message privateFlagNotifySenderB = new Message();
        privateFlagNotifySenderB.setChatType(ChatType.PRIVATE);
        privateFlagNotifySenderB.setSenderId("u3");
        privateFlagNotifySenderB.setReceiverId("u2");
        MessageOptions notifyOptions = new MessageOptions();
        notifyOptions.setNotification(true);
        privateFlagNotifySenderB.setOptions(notifyOptions);

        Message groupNotify = new Message();
        groupNotify.setChatType(ChatType.GROUP);
        groupNotify.setSenderId("u1");
        groupNotify.setGroupId("g9");
        MessageOptions groupNotifyOptions = new MessageOptions();
        groupNotifyOptions.setNotification(true);
        groupNotify.setOptions(groupNotifyOptions);

        for (Message msg : new Message[]{
                privateForward, privateReverse, group, notifySenderA, privateFlagNotifySenderB, groupNotify}) {
            publisher.publish(msg);
            publisher.publishAsync(msg).join();
        }

        verify(queue, times(2)).send(eq(TopicNames.INGRESS), eq("s:u1:u2"), any(byte[].class));
        verify(queue, times(2)).sendAsync(eq(TopicNames.INGRESS), eq("s:u1:u2"), any(byte[].class));
        verify(queue).send(eq(TopicNames.INGRESS), eq("g:g9"), any(byte[].class));
        verify(queue).sendAsync(eq(TopicNames.INGRESS), eq("g:g9"), any(byte[].class));
        verify(queue, times(2)).send(eq(TopicNames.INGRESS), eq("n:u2"), any(byte[].class));
        verify(queue, times(2)).sendAsync(eq(TopicNames.INGRESS), eq("n:u2"), any(byte[].class));
        verify(queue).send(eq(TopicNames.INGRESS), eq("ng:g9"), any(byte[].class));
        verify(queue).sendAsync(eq(TopicNames.INGRESS), eq("ng:g9"), any(byte[].class));
    }
}
