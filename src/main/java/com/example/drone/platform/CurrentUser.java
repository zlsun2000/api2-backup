package com.example.drone.platform;

public record CurrentUser(
        String account,
        String displayName,
        String role,
        String avatarText
) {
}
