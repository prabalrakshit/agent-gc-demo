package com.example.agentdemo.config;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** Read and change {@link DemoSettings} at runtime. */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final DemoSettings settings;

    public SettingsController(DemoSettings settings) {
        this.settings = settings;
    }

    @GetMapping
    public DemoSettings get() {
        return settings;
    }

    @PutMapping
    public DemoSettings update(@RequestBody DemoSettings.Update update) {
        settings.apply(update);
        return settings;
    }

    @PostMapping("/preset/{name}")
    public DemoSettings preset(@PathVariable String name) {
        switch (name) {
            case "baseline" -> settings.apply(DemoSettings.baselinePreset());
            case "tuned" -> settings.apply(DemoSettings.tunedPreset());
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown preset: " + name);
        }
        return settings;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> badRequest(IllegalArgumentException e) {
        return Map.of("error", e.getMessage());
    }
}
