package com.example.drone.agent;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/** 注册 AI Agent 的进度推送通道 /ws/agent。 */
@Configuration
public class AgentWebSocketConfig implements WebSocketConfigurer {

    private final AgentSocketHandler handler;

    public AgentWebSocketConfig(AgentSocketHandler handler) {
        this.handler = handler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/agent")
                .setAllowedOriginPatterns("*");
    }
}
