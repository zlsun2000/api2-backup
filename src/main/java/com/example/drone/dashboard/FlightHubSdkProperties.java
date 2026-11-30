package com.example.drone.dashboard;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 本地 FlightHub SDK 接入参数。
 *
 * <p>默认值与本机已部署底座的网关保持一致，可通过环境变量覆盖，避免把地址写死在业务代码里。</p>
 */
@Component
@ConfigurationProperties(prefix = "flighthub.sdk")
public class FlightHubSdkProperties {

    private boolean enabled = true;
    private String address = "http://47.119.187.177";
    private String port = "30812";
    private String notificationServerAddress =
            "ws://47.119.187.177:30812/openapi/v0.9/notification/ws/v1/notifications";
    private String authHeaderKey = "user_id";
    private String authHeaderValue = "paas_test";
    private String logLevel = "info";
    private boolean liveStreamBridgeEnabled = true;
    private int liveStreamBridgePort = 18080;
    private String liveStreamBridgeUrlType = "agora";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getAddress() {
        return address;
    }

    public void setAddress(String address) {
        this.address = address;
    }

    public String getPort() {
        return port;
    }

    public void setPort(String port) {
        this.port = port;
    }

    public String getNotificationServerAddress() {
        return notificationServerAddress;
    }

    public void setNotificationServerAddress(String notificationServerAddress) {
        this.notificationServerAddress = notificationServerAddress;
    }

    public String getAuthHeaderKey() {
        return authHeaderKey;
    }

    public void setAuthHeaderKey(String authHeaderKey) {
        this.authHeaderKey = authHeaderKey;
    }

    public String getAuthHeaderValue() {
        return authHeaderValue;
    }

    public void setAuthHeaderValue(String authHeaderValue) {
        this.authHeaderValue = authHeaderValue;
    }

    public String getLogLevel() {
        return logLevel;
    }

    public void setLogLevel(String logLevel) {
        this.logLevel = logLevel;
    }

    public boolean isLiveStreamBridgeEnabled() {
        return liveStreamBridgeEnabled;
    }

    public void setLiveStreamBridgeEnabled(boolean liveStreamBridgeEnabled) {
        this.liveStreamBridgeEnabled = liveStreamBridgeEnabled;
    }

    public int getLiveStreamBridgePort() {
        return liveStreamBridgePort;
    }

    public void setLiveStreamBridgePort(int liveStreamBridgePort) {
        this.liveStreamBridgePort = liveStreamBridgePort;
    }

    public String getLiveStreamBridgeUrlType() {
        return liveStreamBridgeUrlType;
    }

    public void setLiveStreamBridgeUrlType(String liveStreamBridgeUrlType) {
        this.liveStreamBridgeUrlType = liveStreamBridgeUrlType;
    }
}
