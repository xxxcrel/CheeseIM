package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class OnlineRouteQueryServiceImplTest {

    @Test
    void shouldReturnRpcSafeMutableListWhenNoRouteExists() {
        OnlineRouteService onlineRouteService = mock(OnlineRouteService.class);
        when(onlineRouteService.findByUser("offline-user")).thenReturn(List.of());

        List<?> routes = new OnlineRouteQueryServiceImpl(onlineRouteService).findByUser("offline-user");

        assertInstanceOf(ArrayList.class, routes);
    }
}
