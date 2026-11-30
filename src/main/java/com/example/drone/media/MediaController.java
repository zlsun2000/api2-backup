package com.example.drone.media;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/media")
public class MediaController {

    private final MediaService mediaService;

    public MediaController(MediaService mediaService) {
        this.mediaService = mediaService;
    }

    @GetMapping
    public MediaModels.MediaListResponse list(
            @RequestParam(required = false) String deviceSn,
            @RequestParam(defaultValue = "all") String fileType,
            @RequestParam(defaultValue = "0") int startIndex,
            @RequestParam(defaultValue = "20") int pageSize
    ) {
        return mediaService.list(deviceSn, fileType, startIndex, pageSize);
    }

    @GetMapping("/devices")
    public MediaModels.MediaOverview overview() {
        return mediaService.overview();
    }

    @GetMapping("/{fileId}/download")
    public MediaModels.DownloadResponse download(@PathVariable long fileId) {
        try {
            return mediaService.download(fileId);
        } catch (Exception error) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "获取下载地址失败：" + message(error), error);
        }
    }

    @PostMapping("/delete")
    public MediaModels.DeleteResponse delete(@RequestBody MediaModels.DeleteRequest request) {
        try {
            return mediaService.delete(request == null ? null : request.fileIds());
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage(), error);
        } catch (Exception error) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "删除媒体文件失败：" + message(error), error);
        }
    }

    private static String message(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
