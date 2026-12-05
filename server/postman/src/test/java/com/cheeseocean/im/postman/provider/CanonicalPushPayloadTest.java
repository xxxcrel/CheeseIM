package com.cheeseocean.im.postman.provider;

import cn.jpush.api.push.model.PushPayload;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.postman.delivery.OfflinePushEventFactory;
import com.cheeseocean.im.postman.entity.PushAttempt;
import com.cheeseocean.im.postman.entity.PushMessage;
import com.cheeseocean.im.postman.service.PushDecisionService;
import com.cheeseocean.im.postman.service.impl.DeviceTokenServiceImpl;
import com.cheeseocean.im.postman.service.impl.MessagePushServiceImpl;
import com.cheeseocean.im.postman.service.impl.OfflinePushServiceImpl;
import com.cheeseocean.im.postman.state.PushStateStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * R10 端到端代码验收测试：覆盖 s:/g:/n:/ng: 四类离线事件经 Factory → Protobuf → MessagePushServiceImpl
 * → OfflinePushServiceImpl → 全部 5 家 PushProvider 负载构造，验证规范会话 ID、seq 与群 ID 原样保留，
 * 且绝不拼装旧 {@code single_} 或 {@code group_null}，也不泄漏内部队列属性。
 */
class CanonicalPushPayloadTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    void allFourCanonicalConversationKindsShouldSurviveEndToEndAcrossAllFiveProviders() throws Exception {
        assertEndToEndCanonicalPayload(
                buildMessage("srv-s-1", ChatType.PRIVATE, "userA", "userB", null, 42L, false),
                "userB", "s:userA:userB", null, 42L, ChatType.PRIVATE.getCode());

        assertEndToEndCanonicalPayload(
                buildMessage("srv-g-1", ChatType.GROUP, "userA", "userB", "group-77", 88L, false),
                "userB", "g:group-77", "group-77", 88L, ChatType.GROUP.getCode());

        assertEndToEndCanonicalPayload(
                buildMessage("srv-n-1", ChatType.NOTIFICATION, "system", "userB", null, 9L, true),
                "userB", "n:userB", null, 9L, ChatType.NOTIFICATION.getCode());

        assertEndToEndCanonicalPayload(
                buildMessage("srv-ng-1", ChatType.GROUP, "system", "userB", "group-77", 15L, true),
                "userB", "ng:group-77", "group-77", 15L, ChatType.GROUP.getCode());
    }

    @Test
    void privateNotificationFlagShouldResolveToPersonalNotificationChannelRatherThanSinglePrefix() throws Exception {
        assertEndToEndCanonicalPayload(
                buildMessage("srv-pn-1", ChatType.PRIVATE, "userA", "userB", null, 23L, true),
                "userB", "n:userB", null, 23L, ChatType.PRIVATE.getCode());
    }

    @Test
    void incompleteGroupOrPrivateMessageShouldNeverSynthesizeSingleOrGroupNull() {
        OfflinePushServiceImpl service = createOfflinePushService(List.of(), mock(DeviceTokenServiceImpl.class));

        Message missingGroupId = new Message();
        missingGroupId.setServerMsgId("srv-bad-group");
        missingGroupId.setChatType(ChatType.GROUP);
        missingGroupId.setReceiverId("userB");

        PushMessage groupPush = invokeBuild(service, "userB", PlatformType.IOS.getCode(), missingGroupId);
        assertNull(groupPush.getConversationID(), "缺失 groupId 时不得拼出 group_null");
        assertNull(groupPush.getGroupID());

        Message missingSenderId = new Message();
        missingSenderId.setServerMsgId("srv-bad-private");
        missingSenderId.setChatType(ChatType.PRIVATE);
        missingSenderId.setReceiverId("userB");

        PushMessage privatePush = invokeBuild(service, "userB", PlatformType.ANDROID.getCode(), missingSenderId);
        assertNull(privatePush.getConversationID(), "缺失 senderId 时不得拼出 single_null_userB");
    }

    @SuppressWarnings("unchecked")
    private void assertEndToEndCanonicalPayload(Message sourceMessage,
                                                String targetUserId,
                                                String expectedConversationId,
                                                String expectedGroupId,
                                                long expectedSeq,
                                                int expectedConversationType) throws Exception {
        OfflinePushEventFactory factory = new OfflinePushEventFactory();
        OfflinePushEvent createdEvent = factory.create(
                targetUserId, sourceMessage, OfflinePushTriggerReason.ROUTE_ABSENT);
        assertEquals(expectedConversationId, createdEvent.getConversationId());
        assertEquals(expectedSeq, createdEvent.getSeq());

        // 经真实 Protobuf 序列化/反序列化，模拟队列传输
        byte[] wireBytes = ProtoOfflinePushEventMapper.toProto(createdEvent).toByteArray();
        OfflinePushEvent decodedEvent = ProtoOfflinePushEventMapper.parse(wireBytes);

        // 模拟 OfflinePushEventListener 清理 triggerReason 后进入 MessagePushServiceImpl -> OfflinePushServiceImpl
        decodedEvent.setTriggerReason(null);

        AtomicReference<PushMessage> capturedIos = new AtomicReference<>();
        AtomicReference<PushMessage> capturedAndroid = new AtomicReference<>();
        PushProvider iosCapture = captureProvider(PlatformType.IOS, "APNs", capturedIos);
        PushProvider androidCapture = captureProvider(PlatformType.ANDROID, "FCM", capturedAndroid);

        DeviceTokenServiceImpl deviceTokenService = mock(DeviceTokenServiceImpl.class);
        when(deviceTokenService.getUserDeviceTokens(targetUserId)).thenReturn(Map.of(
                PlatformType.IOS.getCode(), "ios-token-abcdef123456",
                PlatformType.ANDROID.getCode(), "android-token-abcdef123456"));

        OfflinePushServiceImpl offlinePushService = createOfflinePushService(
                List.of(iosCapture, androidCapture), deviceTokenService);
        MessagePushServiceImpl messagePushService = new MessagePushServiceImpl(
                offlinePushService, new PushDecisionService(), new AcceptingPushStateStore());

        assertTrue(messagePushService.pushOffline(decodedEvent).isSuccess());

        // OfflinePushServiceImpl 在首个平台成功后即短路，因此另外显式通过同源 PushMessage 检查 5 家厂商的 payload 构造。
        PushMessage captured = capturedIos.get() != null ? capturedIos.get() : capturedAndroid.get();
        assertNotNull(captured);
        assertEquals(expectedConversationId, captured.getConversationID());
        assertEquals(expectedGroupId, captured.getGroupID());
        assertEquals(expectedSeq, captured.getSeq());
        assertEquals(expectedConversationType, captured.getConversationType());
        assertEquals(sourceMessage.getServerMsgId(), captured.getMessageID());

        // 1. APNs payload
        APNsPushProvider apns = new APNsPushProvider();
        String apnsJson = apns.buildPayload(captured);
        assertNoLegacyBrokenIdentity(apnsJson);
        Map<String, Object> apnsMap = OBJECT_MAPPER.readValue(apnsJson, new TypeReference<>() {});
        assertEquals(expectedConversationId, apnsMap.get("conversationID"));
        assertEquals(expectedConversationId, apnsMap.get("conversationId"));
        assertEquals(expectedSeq, ((Number) apnsMap.get("seq")).longValue());
        assertEquals(expectedGroupId, apnsMap.get("groupId"));
        assertEquals(expectedGroupId, apnsMap.get("groupID"));
        assertEquals(sourceMessage.getServerMsgId(), apnsMap.get("messageId"));
        assertEquals(sourceMessage.getServerMsgId(), apnsMap.get("messageID"));
        assertEquals(expectedConversationType, ((Number) apnsMap.get("conversationType")).intValue());

        // 2. FCM data payload
        FCMPushProvider fcm = new FCMPushProvider();
        Map<String, String> fcmData = fcm.buildDataPayload(captured);
        assertStringPayload(fcmData, sourceMessage.getServerMsgId(), expectedConversationId,
                expectedGroupId, expectedSeq, expectedConversationType);

        // 3. Huawei push message
        HuaweiPushProvider huawei = new HuaweiPushProvider(mock(RestTemplate.class), OBJECT_MAPPER);
        Map<String, Object> huaweiMsg = huawei.buildPushMessage(captured);
        String huaweiDataJson = (String) huaweiMsg.get("data");
        assertNotNull(huaweiDataJson);
        assertNoLegacyBrokenIdentity(huaweiDataJson);
        Map<String, String> huaweiData = OBJECT_MAPPER.readValue(huaweiDataJson, new TypeReference<>() {});
        assertStringPayload(huaweiData, sourceMessage.getServerMsgId(), expectedConversationId,
                expectedGroupId, expectedSeq, expectedConversationType);

        // 4. Xiaomi push message
        XiaomiPushProvider xiaomi = new XiaomiPushProvider(mock(RestTemplate.class), OBJECT_MAPPER);
        Map<String, Object> xiaomiMsg = xiaomi.buildPushMessage(captured);
        Map<String, String> xiaomiExtra = (Map<String, String>) xiaomiMsg.get("extra");
        assertNotNull(xiaomiExtra);
        assertStringPayload(xiaomiExtra, sourceMessage.getServerMsgId(), expectedConversationId,
                expectedGroupId, expectedSeq, expectedConversationType);

        // 5. JPush payload (both iOS & Android serialization paths)
        JPushProvider jpush = new JPushProvider();
        captured.setPlatformID(PlatformType.IOS.getCode());
        String jpushIosJson = jpush.buildPushPayload(captured).toString();
        assertNoLegacyBrokenIdentity(jpushIosJson);
        assertTrue(jpushIosJson.contains("\"conversationId\":\"" + expectedConversationId + "\""));
        assertTrue(jpushIosJson.contains("\"conversationID\":\"" + expectedConversationId + "\""));
        assertTrue(jpushIosJson.contains("\"seq\":\"" + expectedSeq + "\""));
        if (expectedGroupId != null) {
            assertTrue(jpushIosJson.contains("\"groupId\":\"" + expectedGroupId + "\""));
        }

        captured.setPlatformID(PlatformType.ANDROID.getCode());
        PushPayload jpushAndroid = jpush.buildPushPayload(captured);
        String jpushAndroidJson = jpushAndroid.toString();
        assertNoLegacyBrokenIdentity(jpushAndroidJson);
        assertTrue(jpushAndroidJson.contains("\"conversationId\":\"" + expectedConversationId + "\""));
        assertTrue(jpushAndroidJson.contains("\"seq\":\"" + expectedSeq + "\""));
        if (expectedGroupId != null) {
            assertTrue(jpushAndroidJson.contains("\"groupId\":\"" + expectedGroupId + "\""));
        }
    }

    private static void assertStringPayload(Map<String, String> map,
                                            String expectedMsgId,
                                            String expectedConversationId,
                                            String expectedGroupId,
                                            long expectedSeq,
                                            int expectedConversationType) {
        assertEquals(expectedConversationId, map.get("conversationID"));
        assertEquals(expectedConversationId, map.get("conversationId"));
        assertEquals(Long.toString(expectedSeq), map.get("seq"));
        assertEquals(expectedMsgId, map.get("messageID"));
        assertEquals(expectedMsgId, map.get("messageId"));
        assertEquals(Integer.toString(expectedConversationType), map.get("conversationType"));
        if (expectedGroupId != null) {
            assertEquals(expectedGroupId, map.get("groupId"));
            assertEquals(expectedGroupId, map.get("groupID"));
        } else {
            assertNull(map.get("groupId"));
            assertNull(map.get("groupID"));
        }
        assertFalse(map.containsKey(OfflinePushEvent.TRIGGER_REASON_ATTRIBUTE));
        for (String value : map.values()) {
            assertNoLegacyBrokenIdentity(value);
        }
    }

    private static void assertNoLegacyBrokenIdentity(String text) {
        assertFalse(text.contains("single_"), "负载中不得出现旧 single_ 拼装 ID: " + text);
        assertFalse(text.contains("group_null"), "负载中不得出现旧 group_null 拼装 ID: " + text);
        assertFalse(text.contains(OfflinePushEvent.TRIGGER_REASON_ATTRIBUTE), "内部触发原因不得泄漏到厂商负载: " + text);
    }

    private static Message buildMessage(String serverMsgId,
                                        ChatType chatType,
                                        String senderId,
                                        String receiverId,
                                        String groupId,
                                        long seq,
                                        boolean notification) {
        Message message = new Message();
        message.setServerMsgId(serverMsgId);
        message.setChatType(chatType);
        message.setSenderId(senderId);
        message.setReceiverId(receiverId);
        message.setGroupId(groupId);
        message.setSeq(seq);
        message.setContentType(notification ? ContentType.SYSTEM_NOTIFY : ContentType.TEXT);
        message.setContent("hello payload".getBytes(StandardCharsets.UTF_8));
        MessageOptions options = new MessageOptions();
        options.setNotification(notification);
        options.setNeedOfflinePush(true);
        message.setOptions(options);
        message.setAttributes(Map.of("bizTag", "v1"));
        return message;
    }

    @SuppressWarnings("unchecked")
    private static OfflinePushServiceImpl createOfflinePushService(List<PushProvider> providers,
                                                                   DeviceTokenServiceImpl deviceTokenService) {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        Map<Object, Object> cfg = new HashMap<>();
        cfg.put("userID", "userB");
        cfg.put("enabled", "true");
        cfg.put("maxDailyCount", "100");
        cfg.put("allowDuringQuietTime", "true");
        when(hashOps.entries(anyString())).thenReturn(cfg);

        return new OfflinePushServiceImpl(
                providers,
                deviceTokenService,
                redisTemplate,
                new AcceptingPushStateStore(),
                Runnable::run,
                10,
                500L);
    }

    private static PushMessage invokeBuild(OfflinePushServiceImpl service,
                                           String userId,
                                           Integer platformId,
                                           Message message) {
        return org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "createPushMessageForPlatform", userId, platformId, "title", "body", message);
    }

    private static PushProvider captureProvider(PlatformType platform,
                                                String name,
                                                AtomicReference<PushMessage> sink) {
        return new PushProvider() {
            @Override
            public PushResult sendPush(PushMessage pushMessage) {
                sink.set(pushMessage);
                return PushResult.success("ok", name);
            }

            @Override
            public String getProviderName() {
                return name;
            }

            @Override
            public boolean supportsPlatform(PlatformType platformType) {
                return platformType == platform;
            }

            @Override
            public boolean isAvailable() {
                return true;
            }
        };
    }

    private static final class AcceptingPushStateStore implements PushStateStore {
        @Override
        public PushClaim claimPush(String serverMsgId, String userId) {
            return new PushClaim(new PushAttempt(serverMsgId, userId),
                    com.cheeseocean.im.common.api.enums.DeliveryState.INBOXED, false, ClaimStatus.CLAIMED);
        }

        @Override
        public void cancelAttempt(String serverMsgId, String userId) {
        }

        @Override
        public void recordDeliveryState(String serverMsgId, String userId,
                                        com.cheeseocean.im.common.api.enums.DeliveryState state) {
        }

        @Override
        public Optional<PushAttempt> findAttempt(String serverMsgId, String userId) {
            return Optional.empty();
        }

        @Override
        public Optional<PushAttempt> findAnyAttempt(String serverMsgId) {
            return Optional.empty();
        }

        @Override
        public boolean claimDailyQuota(String userId, int maxDailyCount) {
            return true;
        }

        @Override
        public void releaseDailyQuota(String userId) {
        }

        @Override
        public int getDailyPushCount(String userId) {
            return 0;
        }
    }
}
