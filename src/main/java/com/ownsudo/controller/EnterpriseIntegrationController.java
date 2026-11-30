package com.ownsudo.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/integration")
public class EnterpriseIntegrationController {

    private static final Set<String> DEFAULT_WEBHOOK_HOSTS = Set.of(
            "hooks.slack.com",
            "open.feishu.cn",
            "oapi.dingtalk.com",
            "qyapi.weixin.qq.com",
            "discord.com"
    );

    @Value("${ownagent.integration.allowed-hosts:}")
    private String configuredAllowedHosts;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Sends a real connectivity test to an explicitly allowlisted webhook/MCP endpoint.
     * This endpoint never simulates finance, ERP or SRE operations.
     */
    @PostMapping("/test-webhook")
    public ResponseEntity<Map<String, Object>> testWebhook(@RequestBody Map<String, Object> req) {
        Map<String, Object> result = new LinkedHashMap<>();
        String webhookUrl = req.get("webhookUrl") instanceof String value ? value.trim() : "";
        String channelType = req.get("channelType") instanceof String value ? value.trim().toLowerCase(Locale.ROOT) : "feishu";
        String secret = req.get("secret") instanceof String value ? value : "";

        if (webhookUrl.isBlank()) {
            result.put("ok", false);
            result.put("error", "Webhook 或服务地址不能为空");
            return ResponseEntity.badRequest().body(result);
        }

        URI uri;
        try {
            uri = URI.create(webhookUrl);
            validateWebhookUri(uri);
        } catch (IllegalArgumentException | SecurityException invalid) {
            result.put("ok", false);
            result.put("error", invalid.getMessage());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(result);
        }

        String bodyJson = switch (channelType) {
            case "dingtalk" -> "{\"msgtype\":\"text\",\"text\":{\"content\":\"[OwnAgent] DingTalk webhook connectivity test\"}}";
            case "wechat" -> "{\"msgtype\":\"text\",\"text\":{\"content\":\"[OwnAgent] WeCom webhook connectivity test\"}}";
            case "slack" -> "{\"text\":\"[OwnAgent] Slack webhook connectivity test\"}";
            case "discord" -> "{\"content\":\"[OwnAgent] Discord webhook connectivity test\"}";
            case "custom_mcp" -> "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}";
            case "feishu" -> "{\"msg_type\":\"text\",\"content\":{\"text\":\"[OwnAgent] Feishu webhook connectivity test\"}}";
            default -> {
                result.put("ok", false);
                result.put("error", "不支持的通道类型");
                yield null;
            }
        };
        if (bodyJson == null) return ResponseEntity.badRequest().body(result);

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(6))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json");

            // Bearer credentials are only meaningful for custom MCP endpoints.
            // Standard chat webhooks carry their own token/signature in the provider URL.
            if ("custom_mcp".equals(channelType) && !secret.isBlank()) {
                requestBuilder.header("Authorization", "Bearer " + secret.trim());
            }

            HttpRequest request = requestBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            boolean ok = response.statusCode() >= 200 && response.statusCode() < 300;
            JsonNode responseJson = null;
            try {
                responseJson = objectMapper.readTree(response.body());
            } catch (Exception ignored) {
                // Some webhook providers return an empty body (e.g. Discord 204).
            }
            if (responseJson != null) {
                if (("dingtalk".equals(channelType) || "wechat".equals(channelType))
                        && responseJson.has("errcode")) {
                    ok = ok && responseJson.path("errcode").asInt(-1) == 0;
                }
                if ("feishu".equals(channelType) && responseJson.has("code")) {
                    ok = ok && responseJson.path("code").asInt(-1) == 0;
                }
                if ("custom_mcp".equals(channelType) && responseJson.has("error")) {
                    ok = false;
                }
            }

            result.put("ok", ok);
            result.put("statusCode", response.statusCode());
            result.put("responseBody", truncate(response.body(), 2048));
            result.put("channelType", channelType);
            result.put("testedAt", LocalDateTime.now().toString());
            return ResponseEntity.ok(result);
        } catch (Exception error) {
            result.put("ok", false);
            result.put("error", "Webhook 请求失败: " + error.getClass().getSimpleName());
            result.put("channelType", channelType);
            return ResponseEntity.ok(result);
        }
    }

    private void validateWebhookUri(URI uri) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        int port = uri.getPort();
        if (scheme == null || host == null || uri.getUserInfo() != null || uri.getFragment() != null
                || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
            throw new SecurityException("Webhook 地址必须是有效的 HTTP(S) URL，且不能包含 userinfo 或 fragment");
        }

        String normalizedHost = host.toLowerCase(Locale.ROOT);
        Set<String> allowed = DEFAULT_WEBHOOK_HOSTS.stream().collect(Collectors.toSet());
        if (configuredAllowedHosts != null && !configuredAllowedHosts.isBlank()) {
            allowed.addAll(Arrays.stream(configuredAllowedHosts.split(","))
                    .map(String::trim)
                    .filter(value -> !value.isEmpty())
                    .map(value -> value.toLowerCase(Locale.ROOT))
                    .collect(Collectors.toSet()));
        }

        String hostPort = normalizedHost + ":" + port;
        boolean hostAllowed = allowed.contains(normalizedHost) || allowed.contains(hostPort);
        if (!hostAllowed) {
            throw new SecurityException("Webhook 主机不在允许列表中；自定义 MCP 主机请配置 OWNAGENT_INTEGRATION_ALLOWED_HOSTS");
        }
        if ("http".equalsIgnoreCase(scheme) && !isLoopback(normalizedHost)) {
            throw new SecurityException("非本机 Webhook 必须使用 HTTPS");
        }
        if (port != -1 && port != 80 && port != 443 && !allowed.contains(hostPort)) {
            throw new SecurityException("非标准端口必须在 OWNAGENT_INTEGRATION_ALLOWED_HOSTS 中按 host:port 显式允许");
        }
    }

    private boolean isLoopback(String host) {
        return "localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host);
    }

    private String truncate(String value, int maxLength) {
        if (value == null) return "";
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
