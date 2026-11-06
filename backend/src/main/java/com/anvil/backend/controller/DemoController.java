package com.anvil.backend.controller;

import com.anvil.backend.service.SimulationService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The eight predefined demonstration scenarios. Demos use their own private clusters. */
@RestController
@RequestMapping("/api/demos")
public class DemoController {
    private final SimulationService service;

    public DemoController(SimulationService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> catalog() {
        return service.demoCatalog();
    }

    @PostMapping("/{id}/run")
    public Map<String, Object> run(@PathVariable int id) {
        return service.runDemo(id);
    }
}
