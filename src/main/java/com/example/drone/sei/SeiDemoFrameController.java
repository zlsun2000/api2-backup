package com.example.drone.sei;

import java.time.Duration;

import com.example.drone.imagery.SatelliteFrameRenderer;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 演示回放：模拟相机视角下的卫星画面帧。
 *
 * <p>每一帧按 {@link SeiDemoTrack} 对应样本的位姿，从真实 Esri 卫星瓦片重采样成像，
 * 供前端与 SEI 同步逐帧播放。路径与 SEI 消息中的 {@code demoFrameUrl} 一致。</p>
 */
@RestController
@RequestMapping("/api/sei/demo")
public class SeiDemoFrameController {

    private final SatelliteFrameRenderer renderer;

    public SeiDemoFrameController(SatelliteFrameRenderer renderer) {
        this.renderer = renderer;
    }

    @GetMapping(value = "/frame/{index}", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> frame(@PathVariable int index) {
        byte[] body = renderer.frame(index);
        if (body == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(7)).cachePublic())
                .body(body);
    }
}
