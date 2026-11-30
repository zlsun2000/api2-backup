package com.example.drone.agent;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/** /ws/agent 连接处理，仅用于服务端推送计划与步骤进度。 */
@Component
public class AgentSocketHandler extends TextWebSocketHandler {

    private final AgentSocketHub hub;

    public AgentSocketHandler(AgentSocketHub hub) {
        this.hub = hub;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        hub.register(session);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        hub.unregister(session, status);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        hub.unregister(session, CloseStatus.SERVER_ERROR);
    }
}
