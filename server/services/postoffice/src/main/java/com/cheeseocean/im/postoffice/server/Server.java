package com.cheeseocean.im.postoffice.server;

/**
 * 网关传输服务端生命周期契约（TCP / WebSocket 统一启动与关闭接口）。
 *
 * @author xxxcrel
 */
public interface Server {

    void start() throws Exception;

    void shutdown();
}
