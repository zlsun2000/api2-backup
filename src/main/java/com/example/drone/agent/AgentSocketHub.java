package com.example.drone.agent;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** 管理 /ws/agent 的前端连接，推送计划与步骤进度。 */
@Component
public class AgentSocketHub {

    private static final Logger log = LoggerFactory.getLogger(AgentSocketHub.class);

    private final Set<WebSocketSession> sessions = new CopyOnWriteArraySet<>();

    public void register(WebSocketSession session) {
        sessions.add(session);
        log.info("Agent WebSocket 连接建立：{}，当前连接数={}", session.getId(), sessions.size());
    }

    public void unregister(WebSocketSession session, CloseStatus status) {
        sessions.remove(session);
        log.info("Agent WebSocket 连接关闭：{}，状态={}，当前连接数={}",
                session.getId(), status, sessions.size());
    }

    public int clientCount() {
        return sessions.size();
    }

    public void broadcast(String payload) {
        if (sessions.isEmpty()) {
            return;
        }
        TextMessage message = new TextMessage(payload);
        for (WebSocketSession session : sessions) {
            if (!session.isOpen()) {
                sessions.remove(session);
                continue;
            }
            try {
                synchronized (session) {
                    session.sendMessage(message);
                }
            } catch (IOException | IllegalStateException error) {
                log.debug("Agent WebSocket 发送失败，移除连接 {}：{}", session.getId(), error.getMessage());
                sessions.remove(session);
                try {
                    session.close(CloseStatus.SERVER_ERROR);
                } catch (IOException ignored) {
                    // 连接已不可用
                }
            }
        }
    }

    @PreDestroy
    void shutdown() {
        for (WebSocketSession session : sessions) {
            try {
                session.close(CloseStatus.GOING_AWAY);
            } catch (IOException ignored) {
                // 关闭阶段忽略
            }
        }
        sessions.clear();
    }
}
