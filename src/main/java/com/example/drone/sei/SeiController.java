package com.example.drone.sei;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/sei")
public class SeiController {

    private final SeiOsdService service;

    public SeiController(SeiOsdService service) {
        this.service = service;
    }

    @PostMapping("/start")
    public SeiModels.StartResponse start(@RequestBody(required = false) SeiModels.StartRequest request) {
        return service.start(request);
    }

    @PostMapping("/stop")
    public SeiModels.StatusResponse stop() {
        return service.stop();
    }

    @GetMapping("/status")
    public SeiModels.StatusResponse status() {
        return service.statusResponse();
    }
}
