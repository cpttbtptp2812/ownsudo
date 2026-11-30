package com.ownsudo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ownsudo.entity.GatewayRoute;
import com.ownsudo.repository.GatewayRouteRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 企业级大模型多通道高可用容灾与断路器网关 (Multi-Model Failover Circuit Breaker Gateway)
 * 核心机制：
 * 1. 主通道使用服务端配置的 OpenAI-compatible endpoint；
 * 2. 真实请求失败后累计失败次数并按阈值打开断路器；
 * 3. 故障后 best-effort 尝试后端主机上的 Ollama，未部署时返回明确诊断信息；
 * 4. 断路器三态管理：CLOSED、OPEN、HALF_OPEN。
 */
@Service
public class ModelGatewayService {

    @Autowired
    private GatewayRouteRepository gatewayRouteRepository;

    @Autowired
    private LlmClientService llmClientService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${ownagent.llm.fallback-model:}")
    private String fallbackModel;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    // ── 断路器状态变量 ──
    private volatile String circuitState = "CLOSED"; // CLOSED, OPEN, HALF_OPEN
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong lastFailureTime = new AtomicLong(0);
    private static final int FAILURE_THRESHOLD = 2; // 连续 2 次超时/错误即熔断
    private static final long RECOVERY_TIMEOUT_MS = 30_000; // 30 秒熔断冷却期

    // ── 故障注入演练开关 (用于面试或测试一键演示主通道 3s 超时降级) ──

    /**
     * 故障转移上下文结果
     */
    public static class FailoverContext {
        public boolean triggered = false;
        public String primaryChannel = "未配置";
        public String fallbackChannel = "未配置备用模型";
        public boolean fallbackSucceeded = false;
        public String reason = "";
        public long switchLatencyMs = 0;
        public String circuitState = "CLOSED";
    }

    public String getCircuitState() {
        checkCircuitRecovery();
        return circuitState;
    }

    public void resetCircuit() {
        circuitState = "CLOSED";
        consecutiveFailures.set(0);
    }

    private void checkCircuitRecovery() {
        if ("OPEN".equals(circuitState)) {
            if (System.currentTimeMillis() - lastFailureTime.get() > RECOVERY_TIMEOUT_MS) {
                circuitState = "HALF_OPEN";
            }
        }
    }

    /**
     * 核心多模型高可用流式推流调度入口
     */
    public FailoverContext streamChatWithFailover(
            String customModel,
            Double customTemperature,
            List<Map<String, Object>> messages,
            Consumer<String> onDelta,
            Consumer<String> onReasoning,
            BiConsumer<Integer, Integer> onUsage,
            AtomicBoolean isClientConnected
    ) throws Exception {
        FailoverContext ctx = new FailoverContext();
        checkCircuitRecovery();

        String configuredBaseUrl = llmClientService.getConfig("LLM_BASE_URL", "").trim();
        String configuredModel = llmClientService.getConfig("LLM_MODEL", "").trim();
        String apiKey = llmClientService.getConfig("LLM_API_KEY", llmClientService.getConfig("DEEPSEEK_API_KEY", ""));

        boolean isLocal = configuredBaseUrl.contains("11434") || configuredBaseUrl.contains("localhost") || configuredBaseUrl.contains("127.0.0.1");
        String selectedModel = customModel != null && !customModel.isBlank() ? customModel : configuredModel;
        ctx.primaryChannel = configuredBaseUrl.isBlank()
                ? "主模型未配置"
                : selectedModel + " (" + configuredBaseUrl + ")";
        ctx.fallbackChannel = fallbackModel == null || fallbackModel.isBlank() ? "未配置备用模型" : "Ollama localhost:11434 / " + fallbackModel + "（可用性未探测）";

        // 场景 A: 断路器处于 OPEN 状态，直接熔断走备用通道
        if ("OPEN".equals(circuitState)) {
            long switchStart = System.currentTimeMillis();
            ctx.triggered = true;
            ctx.reason = "主通道处于熔断隔离期 (OPEN)";
            ctx.circuitState = "OPEN";
            onReasoning.accept("\n> ⚠️ **[网关熔断提示]** 主通道处于 OPEN 状态，正在尝试备用端点；若备用端点不可用，将返回诊断提示。\n\n");

            ctx.fallbackSucceeded = executeFallbackStream(messages, onDelta, onReasoning, onUsage, isClientConnected);
            ctx.switchLatencyMs = System.currentTimeMillis() - switchStart;
            if (!ctx.fallbackSucceeded) ctx.reason += "；备用端点未能生成模型回复";
            return ctx;
        }

        if (configuredBaseUrl.isBlank() || configuredModel.isBlank()) {
            long switchStart = System.currentTimeMillis();
            ctx.triggered = true;
            ctx.reason = "主模型服务地址或模型名称未配置";
            ctx.fallbackSucceeded = executeFallbackStream(messages, onDelta, onReasoning, onUsage, isClientConnected);
            ctx.switchLatencyMs = System.currentTimeMillis() - switchStart;
            if (!ctx.fallbackSucceeded) ctx.reason += "；备用模型未成功执行";
            return ctx;
        }

        // 场景 B: 正常 CLOSED 或 HALF_OPEN 状态，尝试主通道
        // Attempt the configured primary model. Failures are handled by the circuit breaker.
        long startCall = System.currentTimeMillis();
        try {
            // 如果主通道未配置有效 API Key 且不是本地，直接降级至备用
            if (!isLocal && (apiKey == null || apiKey.trim().isEmpty() || apiKey.startsWith("sk-***"))) {
                long switchStart = System.currentTimeMillis();
                ctx.triggered = true;
                ctx.reason = "主通道未配置有效 API Key；检查备用模型配置";
                ctx.circuitState = circuitState;

                onReasoning.accept("\n> ℹ️ **[网关路由通知]** 主通道未配置 API Key，正在检查备用模型。\n\n");
                ctx.fallbackSucceeded = executeFallbackStream(messages, onDelta, onReasoning, onUsage, isClientConnected);
                ctx.switchLatencyMs = System.currentTimeMillis() - switchStart;
                if (!ctx.fallbackSucceeded) ctx.reason = "主通道未配置 API Key，且备用模型未成功执行";
                return ctx;
            }

            // 发起主通道真实调用
            llmClientService.streamChat(
                    customModel,
                    customTemperature,
                    messages,
                    onDelta,
                    onReasoning,
                    onUsage,
                    isClientConnected
            );

            // 主通道成功执行，重置失败计数
            recordSuccess();
            ctx.triggered = false;
            ctx.circuitState = circuitState;
            return ctx;

        } catch (Exception e) {
            long switchStart = System.currentTimeMillis();

            String errDesc = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            boolean isTimeout = e instanceof TimeoutException || e instanceof SocketTimeoutException;
            boolean isRateLimit = errDesc.contains("429");

            String failureReason = isTimeout
                    ? "主通道请求超时，触发断路器熔断"
                    : (isRateLimit ? "主通道发生 429 限流，触发断路器降级" : "主通道请求失败 (" + errDesc + ")");

            triggerCircuitFailure(failureReason);

            ctx.triggered = true;
            ctx.reason = failureReason;
            ctx.circuitState = circuitState;
            onReasoning.accept("\n> 🛡️ **[备用通道尝试]** 主通道 (" + ctx.primaryChannel + ") 请求失败，正在尝试备用端点 (" + ctx.fallbackChannel + ")。\n\n");

            ctx.fallbackSucceeded = executeFallbackStream(messages, onDelta, onReasoning, onUsage, isClientConnected);
            ctx.switchLatencyMs = System.currentTimeMillis() - switchStart;
            if (!ctx.fallbackSucceeded) ctx.reason = failureReason + "；备用端点未能生成模型回复";
            return ctx;
        }
    }

    private void recordSuccess() {
        if ("HALF_OPEN".equals(circuitState)) {
            circuitState = "CLOSED";
        }
        consecutiveFailures.set(0);
    }

    private void triggerCircuitFailure(String reason) {
        lastFailureTime.set(System.currentTimeMillis());
        int fails = consecutiveFailures.incrementAndGet();
        if (fails >= FAILURE_THRESHOLD) {
            circuitState = "OPEN";
        }
        System.err.println("[ModelGatewayService] 触发熔断断路器: " + reason + ", 状态: " + circuitState + ", 连续失败: " + fails);
    }

    /**
     * 备用通道流式执行：优先尝试本地 Ollama (11434)，若本地也未开启则使用确定性高仿真离线引擎
     */
    private boolean executeFallbackStream(
            List<Map<String, Object>> messages,
            Consumer<String> onDelta,
            Consumer<String> onReasoning,
            BiConsumer<Integer, Integer> onUsage,
            AtomicBoolean isClientConnected
    ) {
        if (fallbackModel == null || fallbackModel.isBlank()) {
            llmClientService.streamDiagnosticFallback(messages, onDelta, onReasoning, onUsage, isClientConnected);
            return false;
        }
        try {
            String ollamaEndpoint = "http://localhost:11434/v1/chat/completions";
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("model", fallbackModel.trim());
            reqBody.put("messages", messages);
            reqBody.put("stream", true);
            reqBody.put("temperature", 0.7);
            reqBody.put("stream_options", Map.of("include_usage", true));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(ollamaEndpoint))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(reqBody)))
                    .build();

            HttpResponse<java.util.stream.Stream<String>> response = httpClient.send(req, HttpResponse.BodyHandlers.ofLines());
            if (response.statusCode() == 200) {
                try (java.util.stream.Stream<String> stream = response.body()) {
                    var iterator = stream.iterator();
                    while (iterator.hasNext() && isClientConnected.get()) {
                        String line = iterator.next();
                        if (!line.startsWith("data: ")) continue;
                        String data = line.substring(6).trim();
                        if ("[DONE]".equals(data)) break;
                        try {
                            var root = objectMapper.readTree(data);
                            var usage = root.path("usage");
                            int promptTokens = usage.path("prompt_tokens").asInt(0);
                            int completionTokens = usage.path("completion_tokens").asInt(0);
                            if (onUsage != null && (promptTokens > 0 || completionTokens > 0)) {
                                onUsage.accept(promptTokens, completionTokens);
                            }
                            var choices = root.path("choices");
                            if (choices.isArray() && !choices.isEmpty()) {
                                var delta = choices.get(0).path("delta");
                                if (delta.hasNonNull("content")) {
                                    String content = delta.get("content").asText("");
                                    if (!content.isEmpty()) onDelta.accept(content);
                                }
                            }
                        } catch (Exception ignored) {
                            // Ignore malformed individual provider frames; the stream remains best-effort.
                        }
                    }
                }
                return true;
            }
        } catch (Exception ignored) {
            // The fallback endpoint is optional; failures are surfaced as diagnostics below.
        }

        llmClientService.streamDiagnosticFallback(messages, onDelta, onReasoning, onUsage, isClientConnected);
        return false;
    }

    public Map<String, Object> getMetrics() {
        return getGatewayStatus();
    }

    /**
     * 网关健康度指标（提供给前端看板与监控接口）
     */
    public Map<String, Object> getGatewayStatus() {
        checkCircuitRecovery();
        String baseUrl = llmClientService.getConfig("LLM_BASE_URL", "");
        String model = llmClientService.getConfig("LLM_MODEL", "");
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("circuitState", circuitState);
        map.put("consecutiveFailures", consecutiveFailures.get());
        map.put("primaryChannel", baseUrl.isBlank() ? "主模型未配置" : (model.isBlank() ? baseUrl : model + " (" + baseUrl + ")"));
        map.put("fallbackChannel", fallbackModel == null || fallbackModel.isBlank()
                ? "未配置备用模型"
                : "Ollama localhost:11434 / " + fallbackModel + "（可用性未探测）");
        map.put("fallbackStatus", fallbackModel == null || fallbackModel.isBlank() ? "NOT_CONFIGURED" : "NOT_PROBED");
        map.put("recoveryCooldownSec", RECOVERY_TIMEOUT_MS / 1000);
        return map;
    }
}
