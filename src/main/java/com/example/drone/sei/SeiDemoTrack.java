package com.example.drone.sei;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 演示用「录制航线」。
 *
 * <p>模拟器的 WHEP 码流只有 5/7/8 三种 NAL，不会回调 {@code ArSeiInfo} /
 * {@code FovSeiInfo}。为了让 SEI 与 OSD 页面能在卫星底图上演示完整链路，
 * 这里内置一条确定性录制轨迹（围绕机场的椭圆巡线，100 ms 采样，120 秒一轮），
 * 由 {@link SeiOsdService} 按 10 Hz 包装成 SEI、按 2 秒包装成 OSD 经 WebSocket 推送。
 * 轨迹按机场基准点做东北天偏移，因此换机场也能直接复用。</p>
 */
public final class SeiDemoTrack {

    /** 录制采样间隔，也是模拟 SEI 的推送间隔。 */
    public static final int SAMPLE_INTERVAL_MS = 100;

    private static final long DURATION_MS = 120_000;
    private static final double RADIUS_EAST_M = 320.0;
    private static final double RADIUS_NORTH_M = 220.0;
    private static final double BASE_HEIGHT_M = 100.0;
    private static final double HEIGHT_SWING_M = 12.0;
    private static final double BASE_PITCH_DEG = -42.0;
    private static final double PITCH_SWING_DEG = 8.0;
    private static final double GIMBAL_YAW_LEAD_DEG = 12.0;

    /** M4TD 主相机广角端视场角，用于演示 FOV。 */
    public static final double H_FOV_DEG = 84.0;
    public static final double V_FOV_DEG = 50.0;

    /**
     * 单帧录制样本。{@code east/north/up} 为相对机场基准点的偏移（米），
     * 角度为 0–360°，速度单位 m/s；{@code frameIndex} 对应逐帧录制的卫星图帧号。
     */
    public record Sample(
            int frameIndex,
            long offsetMs,
            double east,
            double north,
            double up,
            double headingDeg,
            double gimbalYawDeg,
            double gimbalPitchDeg,
            double gimbalRollDeg,
            double horizontalSpeed,
            double verticalSpeed
    ) {
    }

    private final List<Sample> samples;

    public SeiDemoTrack() {
        this.samples = Collections.unmodifiableList(record());
    }

    public int sampleCount() {
        return samples.size();
    }

    public long durationMs() {
        return DURATION_MS;
    }

    /** 按已播放时长取样本，自动循环。 */
    public Sample sampleAt(long elapsedMs) {
        long normalized = Math.floorMod(elapsedMs, DURATION_MS);
        int index = (int) (normalized / SAMPLE_INTERVAL_MS);
        return samples.get(Math.min(index, samples.size() - 1));
    }

    private static List<Sample> record() {
        int count = (int) (DURATION_MS / SAMPLE_INTERVAL_MS);
        List<Sample> list = new ArrayList<>(count);
        double omega = 2 * Math.PI / (DURATION_MS / 1000.0);
        for (int index = 0; index < count; index++) {
            long offset = (long) index * SAMPLE_INTERVAL_MS;
            double theta = omega * offset / 1000.0;
            double east = RADIUS_EAST_M * Math.cos(theta);
            double north = RADIUS_NORTH_M * Math.sin(theta);
            double up = BASE_HEIGHT_M + HEIGHT_SWING_M * Math.sin(2 * theta);
            double velocityEast = -RADIUS_EAST_M * omega * Math.sin(theta);
            double velocityNorth = RADIUS_NORTH_M * omega * Math.cos(theta);
            double heading = normalizeDegrees(Math.toDegrees(Math.atan2(velocityEast, velocityNorth)));
            double speed = Math.hypot(velocityEast, velocityNorth);
            double gimbalYaw = normalizeDegrees(heading + GIMBAL_YAW_LEAD_DEG);
            double gimbalPitch = BASE_PITCH_DEG + PITCH_SWING_DEG * Math.sin(2 * theta);
            list.add(new Sample(
                    index,
                    offset,
                    round3(east),
                    round3(north),
                    round3(up),
                    round3(heading),
                    round3(gimbalYaw),
                    round3(gimbalPitch),
                    0.0,
                    round3(speed),
                    0.0
            ));
        }
        return list;
    }

    private static double normalizeDegrees(double degrees) {
        double normalized = degrees % 360.0;
        return normalized < 0 ? normalized + 360.0 : normalized;
    }

    private static double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
