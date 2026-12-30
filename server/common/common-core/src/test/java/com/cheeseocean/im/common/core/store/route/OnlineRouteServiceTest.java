package com.cheeseocean.im.common.core.store.route;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 单元测试覆盖 {@link OnlineRouteService} 新增默认注销契约的委托与过滤语义。
 *
 * @author xxxcrel
 */
class OnlineRouteServiceTest {

    @Test
    void defaultFourArgUnregisterShouldDelegateToThreeArg() {
        List<String> calls = new ArrayList<>();
        OnlineRouteService service = recordingService(calls);

        service.unregister("u1", "ios-1", "sess-1", "conn-1");

        assertEquals(List.of("u1|ios-1|conn-1"), calls);
    }

    @Test
    void defaultUnregisterBatchShouldSkipInvalidItemsAndDelegateValidOnes() {
        List<String> calls = new ArrayList<>();
        OnlineRouteService service = recordingService(calls);

        service.unregisterBatch(Arrays.asList(
                null,
                new RouteUnregister(null, "ios-0", "s0", "c0"),
                new RouteUnregister(" ", "ios-0", "s0", "c0"),
                new RouteUnregister("u0", " ", "s0", "c0"),
                new RouteUnregister("u0", "ios-0", "s0", null),
                new RouteUnregister("u0", "ios-0", "s0", " "),
                new RouteUnregister("u1", "ios-1", "s1", "c1"),
                new RouteUnregister("u2", "ios-2", null, "c2")));

        assertEquals(List.of("u1|ios-1|c1", "u2|ios-2|c2"), calls);
    }

    private static OnlineRouteService recordingService(List<String> calls) {
        return new OnlineRouteService() {
            @Override
            public void register(RouteSnapshot snapshot) {
            }

            @Override
            public void unregister(String userId, String deviceId, String connectionId) {
                calls.add(userId + "|" + deviceId + "|" + connectionId);
            }

            @Override
            public List<RouteSnapshot> findByUser(String userId) {
                return List.of();
            }

            @Override
            public List<RouteSnapshot> findBySession(String sessionId) {
                return List.of();
            }
        };
    }
}
