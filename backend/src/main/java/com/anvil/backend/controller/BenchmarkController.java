package com.anvil.backend.controller;

import com.anvil.backend.service.SimulationService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Runs the performance benchmark and returns measurements plus generated SVG graphs. */
@RestController
@RequestMapping("/api/benchmark")
public class BenchmarkController {

    public record BenchmarkRequest(String size) {
    }

    private final SimulationService service;

    public BenchmarkController(SimulationService service) {
        this.service = service;
    }

    @PostMapping("/run")
    public Map<String, Object> run(@RequestBody(required = false) BenchmarkRequest req) {
        return service.runBenchmark(req == null ? "quick" : req.size());
    }

    @GetMapping("/latest")
    public Map<String, Object> latest() {
        return service.latestBenchmark();
    }
}
