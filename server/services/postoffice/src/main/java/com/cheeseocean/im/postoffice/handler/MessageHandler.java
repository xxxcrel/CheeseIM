package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import lombok.Data;

/**
 * 消息处理器接口
 * 定义各种消息类型的处理方法
 *
 * @author xxxcrel
 */
public interface MessageHandler {

    /**
     * 处理消息
     *
     * @param connection 用户连接
     * @param envelope 客户端统一消息包
     * @return 处理结果
     */
    HandleResult handle(UserConnection connection, ClientEnvelope envelope);

    /**
     * 获取支持的命令类型
     *
     * @return 命令类型
     */
    CommandType getSupportedCommand();

    /**
     * 处理结果类
     */
    @Data
    class HandleResult {
        private boolean success;
        private String errorMessage;
        private ServerEnvelope responseEnvelope;
        private boolean shouldClose;

        public HandleResult() {
        }

        public HandleResult(boolean success) {
            this.success = success;
        }

        public HandleResult(boolean success, String errorMessage) {
            this.success = success;
            this.errorMessage = errorMessage;
        }

        public static HandleResult success() {
            return new HandleResult(true);
        }

        public static HandleResult success(ServerEnvelope responseEnvelope) {
            HandleResult result = new HandleResult(true);
            result.setResponseEnvelope(responseEnvelope);
            return result;
        }

        public static HandleResult failure(String errorMessage) {
            return new HandleResult(false, errorMessage);
        }

        public static HandleResult failure(String errorMessage, ServerEnvelope responseEnvelope) {
            HandleResult result = new HandleResult(false, errorMessage);
            result.setResponseEnvelope(responseEnvelope);
            return result;
        }

        public static HandleResult failureAndClose(String errorMessage, ServerEnvelope responseEnvelope) {
            HandleResult result = failure(errorMessage, responseEnvelope);
            result.setShouldClose(true);
            return result;
        }

        public boolean isCloseConnection() {
            return shouldClose;
        }
    }
}
