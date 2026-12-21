package com.cheeseocean.im.postoffice.send;

import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P0-07 网关侧群发送权限缓存测试：验证不同成员版本禁止用 Math.max 合并，
 * 发现版本升级时必须作废旧版本缓存并整组回源权威 postbook。
 *
 * @author xxxcrel
 */
class P007GatewayGroupPermissionCacheTest {

    @Test
    void versionBumpOnPartialCacheHitMustRequeryAllSendersInsteadOfMergingStaleDecision() throws Exception {
        GroupMessageSendPermissionService remote = mock(GroupMessageSendPermissionService.class);

        GroupMessageSendPermissionResult v10OnlyA = new GroupMessageSendPermissionResult();
        v10OnlyA.setGroupId("crew");
        v10OnlyA.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        v10OnlyA.setMembershipVersion(10L);
        v10OnlyA.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.ALLOWED, 0L)));

        GroupMessageSendPermissionResult v11OnlyB = new GroupMessageSendPermissionResult();
        v11OnlyB.setGroupId("crew");
        v11OnlyB.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        v11OnlyB.setMembershipVersion(11L);
        v11OnlyB.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("B", GroupSendPermissionCode.ALLOWED, 0L)));

        GroupMessageSendPermissionResult v11Full = new GroupMessageSendPermissionResult();
        v11Full.setGroupId("crew");
        v11Full.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        v11Full.setMembershipVersion(11L);
        v11Full.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.NOT_MEMBER, 0L),
                GroupMessageSendPermissionDecision.of("B", GroupSendPermissionCode.ALLOWED, 0L)));

        when(remote.check(argThat(req -> req != null && List.of("A").equals(req.getSenderIds()))))
                .thenReturn(v10OnlyA);
        when(remote.check(argThat(req -> req != null && List.of("B").equals(req.getSenderIds()))))
                .thenReturn(v11OnlyB);
        when(remote.check(argThat(req -> req != null && List.of("A", "B").equals(req.getSenderIds()))))
                .thenReturn(v11Full);

        Class<?> proxyClass = Class.forName(
                "com.cheeseocean.im.postoffice.send.LocalMessageSendService$ShortTtlGroupChatPermissionProxy");
        Constructor<?> ctor = proxyClass.getDeclaredConstructor(Supplier.class, long.class, int.class);
        ctor.setAccessible(true);
        GroupMessageSendPermissionService proxy = (GroupMessageSendPermissionService) ctor.newInstance(
                (Supplier<GroupMessageSendPermissionService>) () -> remote, 5_000L, 1_000);

        // 1. 先缓存 A（版本 10，允许）
        GroupMessageSendPermissionRequest r1 = new GroupMessageSendPermissionRequest();
        r1.setGroupId("crew");
        r1.setSenderIds(List.of("A"));
        assertTrue(proxy.check(r1).decisionFor("A").isAllowed());

        // 2. 紧接着查询 [A, B]：B 回源返回版本 11 != A 的缓存版本 10，必须整组重查并在版本 11 下拒绝已退群的 A
        GroupMessageSendPermissionRequest r2 = new GroupMessageSendPermissionRequest();
        r2.setGroupId("crew");
        r2.setSenderIds(List.of("A", "B"));
        GroupMessageSendPermissionResult merged = proxy.check(r2);

        assertEquals(11L, merged.getMembershipVersion());
        assertFalse(merged.decisionFor("A").isAllowed(), "版本变更后不得保留旧版本缓存的 A 允许结论");
        assertEquals(GroupSendPermissionCode.NOT_MEMBER, merged.decisionFor("A").permission());
        assertTrue(merged.decisionFor("B").isAllowed());
    }
}
