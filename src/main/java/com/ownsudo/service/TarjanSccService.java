package com.ownsudo.service;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class TarjanSccService {

    public static class TarjanReport {
        private boolean hasCycle;
        private boolean isAcyclic;
        private int totalVertices;
        private int sccCount;
        private List<List<String>> sccComponents;
        private List<String> topologicalOrder;
        private List<Map<String, String>> diagnostics;

        public boolean isHasCycle() { return hasCycle; }
        public void setHasCycle(boolean hasCycle) { this.hasCycle = hasCycle; }
        public boolean isAcyclic() { return isAcyclic; }
        public void setAcyclic(boolean acyclic) { isAcyclic = acyclic; }
        public int getTotalVertices() { return totalVertices; }
        public void setTotalVertices(int totalVertices) { this.totalVertices = totalVertices; }
        public int getSccCount() { return sccCount; }
        public void setSccCount(int sccCount) { this.sccCount = sccCount; }
        public List<List<String>> getSccComponents() { return sccComponents; }
        public void setSccComponents(List<List<String>> sccComponents) { this.sccComponents = sccComponents; }
        public List<String> getTopologicalOrder() { return topologicalOrder; }
        public void setTopologicalOrder(List<String> topologicalOrder) { this.topologicalOrder = topologicalOrder; }
        public List<Map<String, String>> getDiagnostics() { return diagnostics; }
        public void setDiagnostics(List<Map<String, String>> diagnostics) { this.diagnostics = diagnostics; }
    }

    public TarjanReport analyzeGraph(List<String> nodeIds, Map<String, List<String>> dependencies) {
        TarjanReport report = new TarjanReport();
        report.setTotalVertices(nodeIds.size());

        Map<String, Integer> indices = new HashMap<>();
        Map<String, Integer> lowlinks = new HashMap<>();
        Set<String> onStack = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        List<List<String>> sccs = new ArrayList<>();
        int[] index = {0};

        // Build adjacency list (dependency -> target) and indegree for a real topological sort.
        Map<String, List<String>> adj = new HashMap<>();
        Map<String, Integer> indegree = new HashMap<>();
        boolean hasSelfLoop = false;
        for (String id : nodeIds) {
            adj.put(id, new ArrayList<>());
            indegree.put(id, 0);
        }
        for (Map.Entry<String, List<String>> entry : dependencies.entrySet()) {
            String target = entry.getKey();
            if (!adj.containsKey(target)) continue;
            for (String dep : entry.getValue()) {
                if (adj.containsKey(dep)) {
                    adj.get(dep).add(target);
                    indegree.merge(target, 1, Integer::sum);
                    if (dep.equals(target)) hasSelfLoop = true;
                }
            }
        }

        for (String u : nodeIds) {
            if (!indices.containsKey(u)) {
                strongConnect(u, adj, indices, lowlinks, onStack, stack, sccs, index);
            }
        }

        report.setSccCount(sccs.size());
        report.setSccComponents(sccs);

        boolean multiNodeCycle = sccs.stream().anyMatch(component -> component.size() > 1);
        List<String> topologicalOrder = new ArrayList<>();
        Deque<String> ready = new ArrayDeque<>();
        for (String id : nodeIds) {
            if (indegree.getOrDefault(id, 0) == 0) ready.addLast(id);
        }
        while (!ready.isEmpty()) {
            String current = ready.removeFirst();
            topologicalOrder.add(current);
            for (String target : adj.getOrDefault(current, Collections.emptyList())) {
                int remaining = indegree.merge(target, -1, Integer::sum);
                if (remaining == 0) ready.addLast(target);
            }
        }

        boolean hasCycle = multiNodeCycle || hasSelfLoop || topologicalOrder.size() != nodeIds.size();
        report.setHasCycle(hasCycle);
        report.setAcyclic(!hasCycle);
        report.setTopologicalOrder(hasCycle ? Collections.emptyList() : topologicalOrder);

        List<Map<String, String>> diags = new ArrayList<>();
        if (hasCycle) {
            diags.add(Map.of("level", "ERROR", "msg", "Dependency graph contains a cycle (including self-loops); execution must be blocked."));
        } else {
            diags.add(Map.of("level", "INFO", "msg", "No dependency cycles detected; topological order was derived from the declared dependency edges."));
        }
        report.setDiagnostics(diags);

        return report;
    }

    private void strongConnect(
            String v,
            Map<String, List<String>> adj,
            Map<String, Integer> indices,
            Map<String, Integer> lowlinks,
            Set<String> onStack,
            Deque<String> stack,
            List<List<String>> sccs,
            int[] index
    ) {
        indices.put(v, index[0]);
        lowlinks.put(v, index[0]);
        index[0]++;
        stack.push(v);
        onStack.add(v);

        List<String> neighbors = adj.getOrDefault(v, Collections.emptyList());
        for (String w : neighbors) {
            if (!indices.containsKey(w)) {
                strongConnect(w, adj, indices, lowlinks, onStack, stack, sccs, index);
                lowlinks.put(v, Math.min(lowlinks.get(v), lowlinks.get(w)));
            } else if (onStack.contains(w)) {
                lowlinks.put(v, Math.min(lowlinks.get(v), indices.get(w)));
            }
        }

        if (lowlinks.get(v).equals(indices.get(v))) {
            List<String> component = new ArrayList<>();
            String w;
            do {
                w = stack.pop();
                onStack.remove(w);
                component.add(w);
            } while (!w.equals(v));
            sccs.add(component);
        }
    }
}