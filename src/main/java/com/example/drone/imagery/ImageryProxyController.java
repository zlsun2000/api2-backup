package com.example.drone.imagery;

import java.time.Duration;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 卫星影像瓦片代理。
 *
 * <p>Cesium 默认从浏览器直连 Esri / 高德瓦片服务，客户端网络受限或跨域时会一直显示深色地球。
 * 这里把瓦片改为经后端同源代理：浏览器只访问 {@code /api/imagery/...}，由服务器出口拉取瓦片，
 * 避免 CORS、混合内容与客户端网络差异；拉取与缓存逻辑见 {@link SatelliteTileService}。</p>
 */
@RestController
@RequestMapping("/api/imagery")
public class ImageryProxyController {

    private final SatelliteTileService tiles;

    public ImageryProxyController(SatelliteTileService tiles) {
        this.tiles = tiles;
    }

    @GetMapping(value = "/{source}/{z}/{x}/{y}", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> tile(
            @PathVariable String source,
            @PathVariable int z,
            @PathVariable int x,
            @PathVariable int y
    ) {
        byte[] body = tiles.tile(source, z, x, y);
        if (body == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofHours(24)).cachePublic())
                .body(body);
    }
}
