package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import lombok.Data;

/**
 * 网关客户端命令处理器接口，按 {@link CommandType} 路由处理上行请求。
 *
 * @author xxxcrel
 */
public interface MessageHandler {

    /** 处理客户端上行命令并返回响应或关闭连接指令。 */
    HandleResult handle(UserConnection connection, ClientEnvelope envelope);

    /** 返回当前处理器绑定的命令类型。 */
    CommandType getSupportedCommand();

    /** 命令处理结果与响应信封封装。 */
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
