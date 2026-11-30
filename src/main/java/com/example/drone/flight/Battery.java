package com.example.drone.flight;

public final class Battery {
    private static final int LOW_PERCENT = 20;

    private Battery() {
    }

    public static String estimateRemaining(int percent) {
        if (percent < LOW_PERCENT) {
            return "low";
        }
        return "ok";
    }
}
