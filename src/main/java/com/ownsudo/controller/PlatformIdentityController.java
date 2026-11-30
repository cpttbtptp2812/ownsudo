package com.ownsudo.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/platform")
public class PlatformIdentityController {
    @GetMapping("/identity")
    public ResponseEntity<Map<String, Object>> identity() {
        return ResponseEntity.ok(Map.of(
                "authenticated", true,
                "scope", "platform-admin",
                "authModel", "single-platform-key"));
    }
}
