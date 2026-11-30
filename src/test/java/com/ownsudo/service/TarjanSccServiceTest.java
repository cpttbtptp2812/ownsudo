package com.ownsudo.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TarjanSccServiceTest {

    private final TarjanSccService service = new TarjanSccService();

    @Test
    void derivesTopologicalOrderFromDependenciesRatherThanInputOrder() {
        var report = service.analyzeGraph(
                List.of("deploy", "build", "test"),
                Map.of(
                        "test", List.of(),
                        "build", List.of("test"),
                        "deploy", List.of("build")
                )
        );

        assertFalse(report.isHasCycle());
        assertTrue(report.isAcyclic());
        assertEquals(List.of("test", "build", "deploy"), report.getTopologicalOrder());
    }

    @Test
    void detectsMultiNodeCycle() {
        var report = service.analyzeGraph(
                List.of("a", "b"),
                Map.of("a", List.of("b"), "b", List.of("a"))
        );

        assertTrue(report.isHasCycle());
        assertFalse(report.isAcyclic());
        assertTrue(report.getTopologicalOrder().isEmpty());
    }

    @Test
    void detectsSelfLoop() {
        var report = service.analyzeGraph(
                List.of("a"),
                Map.of("a", List.of("a"))
        );

        assertTrue(report.isHasCycle());
        assertFalse(report.isAcyclic());
        assertTrue(report.getTopologicalOrder().isEmpty());
    }
}
