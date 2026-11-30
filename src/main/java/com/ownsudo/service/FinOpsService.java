package com.ownsudo.service;

import com.ownsudo.repository.NodeExecutionRepository;
import com.ownsudo.repository.WorkflowInstanceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class FinOpsService {

    @Autowired
    private WorkflowInstanceRepository instanceRepository;

    @Autowired
    private NodeExecutionRepository nodeExecutionRepository;

    /**
     * Return only measured runtime counters. Provider cost, labor savings and ROI
     * are intentionally omitted until their source data is actually persisted.
     */
    public Map<String, Object> getFinOpsMetrics() {
        var instances = instanceRepository.findAll();
        long totalInstances = instances.size();
        long completedInstances = instances.stream()
                .filter(i -> "COMPLETED".equalsIgnoreCase(i.getStatus()))
                .count();
        long failedInstances = instances.stream()
                .filter(i -> "FAILED".equalsIgnoreCase(i.getStatus()))
                .count();
        long totalTokens = nodeExecutionRepository.findAll().stream()
                .mapToLong(e -> e.getCostTokens() != null ? e.getCostTokens() : 0)
                .sum();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("totalInstances", totalInstances);
        result.put("completedInstances", completedInstances);
        result.put("failedInstances", failedInstances);
        result.put("totalTokensRecorded", totalTokens);
        result.put("costAvailable", false);
        result.put("costUnavailableReason",
                "当前执行记录未持久化可核验的 Provider 价格与实际账单；不推算费用、节省工时或 ROI。");
        result.put("timestamp", LocalDateTime.now().toString());
        return result;
    }
}
