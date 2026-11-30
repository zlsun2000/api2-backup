package com.example.drone.sei;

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

/**
 * 管理 /ws/sei 的前端连接。发送时按 session 串行化，避免并发 send 导致状态异常。
 */
@Component
public class SeiSocketHub {

    private static final Logger log = LoggerFactory.getLogger(SeiSocketHub.class);

    private final Set<WebSocketSession> sessions = new CopyOnWriteArraySet<>();

    public void register(WebSocketSession session) {
        sessions.add(session);
        log.info("SEI WebSocket 连接建立：{}，当前连接数={}", session.getId(), sessions.size());
    }

    public void unregister(WebSocketSession session, CloseStatus status) {
        sessions.remove(session);
        log.info("SEI WebSocket 连接关闭：{}，状态={}，当前连接数={}",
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
            send(session, message);
        }
    }

    private void send(WebSocketSession session, TextMessage message) {
        if (!session.isOpen()) {
            sessions.remove(session);
            return;
        }
        try {
            synchronized (session) {
                session.sendMessage(message);
            }
        } catch (IOException | IllegalStateException error) {
            log.debug("SEI WebSocket 发送失败，移除连接 {}：{}", session.getId(), error.getMessage());
            sessions.remove(session);
            try {
                session.close(CloseStatus.SERVER_ERROR);
            } catch (IOException ignored) {
                // 连接已不可用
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
