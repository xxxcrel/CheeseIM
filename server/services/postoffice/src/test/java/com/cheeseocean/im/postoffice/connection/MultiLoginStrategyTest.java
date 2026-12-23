package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.enums.PlatformType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MultiLoginStrategy} 单元测试，覆盖枚举解析与四种多端互踢策略。
 *
 * @author xxxcrel
 */
class MultiLoginStrategyTest {

    @Test
    void fromCodeShouldResolveAllStrategiesAndFallbackToDefault() {
        assertEquals(MultiLoginStrategy.DEFAULT_NOT_KICK, MultiLoginStrategy.fromCode(0));
        assertEquals(MultiLoginStrategy.PC_AND_OTHER, MultiLoginStrategy.fromCode(1));
        assertEquals(MultiLoginStrategy.SAME_TERMINAL_KICK, MultiLoginStrategy.fromCode(2));
        assertEquals(MultiLoginStrategy.SAME_CLASS_KICK, MultiLoginStrategy.fromCode(3));
        assertEquals(MultiLoginStrategy.DEFAULT_NOT_KICK, MultiLoginStrategy.fromCode(999));
    }

    @Test
    void strategiesShouldComputeConnectionsToKickAccurately() {
        UserConnection iosOld = conn("c-ios", PlatformType.IOS);
        UserConnection androidOld = conn("c-android", PlatformType.ANDROID);
        UserConnection winOld = conn("c-win", PlatformType.WINDOWS);
        UserConnection webOld = conn("c-web", PlatformType.WEB);
        List<UserConnection> existing = List.of(iosOld, androidOld, winOld, webOld);

        UserConnection newIos = conn("new-ios", PlatformType.IOS);
        UserConnection newWin = conn("new-win", PlatformType.WINDOWS);
        UserConnection newMac = conn("new-mac", PlatformType.OSX);
        UserConnection newMiniWeb = conn("new-mini", PlatformType.MINI_WEB);

        assertTrue(MultiLoginStrategy.DEFAULT_NOT_KICK.getConnectionsToKick(newIos, existing).isEmpty());

        assertTrue(MultiLoginStrategy.PC_AND_OTHER.getConnectionsToKick(newWin, existing).isEmpty());
        assertEquals(List.of(iosOld),
                MultiLoginStrategy.PC_AND_OTHER.getConnectionsToKick(newIos, existing));

        assertEquals(List.of(iosOld),
                MultiLoginStrategy.SAME_TERMINAL_KICK.getConnectionsToKick(newIos, existing));

        assertEquals(List.of(iosOld, androidOld),
                MultiLoginStrategy.SAME_CLASS_KICK.getConnectionsToKick(newIos, existing));
        assertEquals(List.of(winOld),
                MultiLoginStrategy.SAME_CLASS_KICK.getConnectionsToKick(newMac, existing));
        assertEquals(List.of(webOld),
                MultiLoginStrategy.SAME_CLASS_KICK.getConnectionsToKick(newMiniWeb, existing));
    }

    @Test
    void platformClassNameShouldClassifyAllPlatformCategories() {
        assertEquals("MOBILE", MultiLoginStrategy.platformClassName(PlatformType.IOS));
        assertEquals("MOBILE", MultiLoginStrategy.platformClassName(PlatformType.ANDROID));
        assertEquals("PC", MultiLoginStrategy.platformClassName(PlatformType.WINDOWS));
        assertEquals("PC", MultiLoginStrategy.platformClassName(PlatformType.OSX));
        assertEquals("WEB", MultiLoginStrategy.platformClassName(PlatformType.WEB));
        assertEquals("WEB", MultiLoginStrategy.platformClassName(PlatformType.MINI_WEB));
        assertEquals("UNKNOWN", MultiLoginStrategy.platformClassName(PlatformType.UNKNOWN));
        assertEquals("UNKNOWN", MultiLoginStrategy.platformClassName(null));
    }

    private static UserConnection conn(String id, PlatformType platformType) {
        UserConnection conn = new UserConnection();
        conn.setConnectionId(id);
        conn.setPlatformType(platformType);
        return conn;
    }
}
