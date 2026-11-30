package com.ownsudo.controller;

import com.ownsudo.repository.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class HealthController {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private WorkflowInstanceRepository instanceRepository;

    @Autowired
    private AgentSkillRepository skillRepository;

    @Autowired
    private McpToolRepository toolRepository;

    @Autowired
    private KnowledgeChunkRepository knowledgeRepository;

    @Autowired
    private MerkleBlockRepository blockRepository;

    @Autowired
    private GatewayRouteRepository gatewayRepository;

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> map = new LinkedHashMap<>();
        boolean databaseConnected = false;
        String dbInfo = "Unavailable";

        try (Connection conn = dataSource.getConnection()) {
            databaseConnected = conn.isValid(2);
            if (databaseConnected) {
                dbInfo = conn.getMetaData().getDatabaseProductName() + " "
                        + conn.getMetaData().getDatabaseProductVersion();
            }
        } catch (Exception e) {
            dbInfo = "Unavailable: " + e.getClass().getSimpleName();
        }

        map.put("ok", databaseConnected);
        map.put("status", databaseConnected ? "UP" : "DEGRADED");
        map.put("service", "ownsudo-engine");
        map.put("runtime", "Java 21 · Spring Boot 3");
        map.put("db", dbInfo);
        map.put("databaseConnected", databaseConnected);
        map.put("timestamp", LocalDateTime.now().toString());

        if (databaseConnected) {
            map.put("workflowRuns", safeCount(instanceRepository::count));
            map.put("skillsCount", safeCount(skillRepository::count));
            map.put("mcpToolsCount", safeCount(toolRepository::count));
            map.put("ragChunks", safeCount(knowledgeRepository::count));
            map.put("merkleBlocks", safeCount(blockRepository::count));
            map.put("activeRoutes", safeCount(gatewayRepository::count));
        }

        return ResponseEntity.status(databaseConnected ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(map);
    }

    /**
     * Validates the platform admin credential. This route is protected by
     * PlatformAdminApiKeyFilter and never returns credential material.
     */
    @GetMapping("/admin/session")
    public ResponseEntity<Map<String, Object>> adminSession() {
        return ResponseEntity.ok(Map.of("ok", true, "role", "ADMIN"));
    }

    private Long safeCount(java.util.function.Supplier<Long> counter) {
        try {
            return counter.get();
        } catch (Exception ignored) {
            return null;
        }
    }
}
