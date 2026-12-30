package com.bu.management.integration;

import com.bu.management.config.PiRunnerProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 内置 {@code pi-runner} 编码执行器 HTTP 客户端（L3 隔离容器传输层）。
 *
 * <p>严格对齐 {@code pi-runner} API 契约：
 * <ul>
 *   <li>鉴权 Header 使用 {@code X-Runner-Token}，未配置 {@code apiToken} 一律 fail-closed 拒绝发请求；</li>
 *   <li>日志与异常消息严禁泄露 {@code apiKey}、{@code token}、{@code X-Runner-Token} 等敏感凭据；</li>
 *   <li>区分确定性 4xx 错误（{@link ClientErrorException}）与瞬时网络/5xx 故障（{@link TransientPiRunnerException}）；</li>
 *   <li>不提供任何合并 PR/MR 接口——严禁自动合并主干。</li>
 * </ul>
 */
@Slf4j
@Component
public class PiRunnerClient {

    public static final String HEADER_RUNNER_TOKEN = "X-Runner-Token";

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private static final int MAX_ERROR_BODY_CHARS = 200;

    private final PiRunnerProperties properties;

    private final ObjectMapper objectMapper;

    private final HttpClient httpClient;

    /** 确定性客户端错误（HTTP 4xx），不应重试、直接判失败。 */
    public static class ClientErrorException extends IllegalStateException {
        private final int statusCode;

        public ClientErrorException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        public int getStatusCode() {
            return statusCode;
        }
    }

    /** 瞬时网络/超时/5xx 故障：远端状态可能已生效，轮询可有限重试，耗尽后必须转 UNKNOWN。 */
    public static class TransientPiRunnerException extends IllegalStateException {
        public TransientPiRunnerException(String message) {
            super(message);
        }

        public TransientPiRunnerException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record HealthResult(boolean ok, String piVersion, Integer activeRuns, Integer maxConcurrent) {
    }

    public record ModelConfig(String provider, String id, String baseUrl, String apiKey, String proxy) {
    }

    public record GitAuth(String token, String username) {
    }

    public record YunxiaoConfig(String edition, String baseUrl, String organizationId, String token) {
    }

    public record StartRunRequest(
            String runId,
            String title,
            String repoUrl,
            String baseBranch,
            String workBranch,
            String prompt,
            String systemPrompt,
            String workDir,
            String testCommand,
            long timeoutSeconds,
            ModelConfig model,
            String gitPlatform,
            GitAuth gitAuth,
            YunxiaoConfig yunxiao) {
    }

    public record StartRunResult(String runnerRunId, String status, String workBranch) {
    }

    public record RunStatusResult(
            String runnerRunId,
            String runId,
            String status,
            String workBranch,
            String baseBranch,
            String commitSha,
            String mrUrl,
            String diffSummary,
            String testSummary,
            String logsTail,
            String errorMessage,
            Long durationMs,
            String startedAt,
            String finishedAt) {
    }

    @Autowired
    public PiRunnerClient(PiRunnerProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build());
    }

    public PiRunnerClient(PiRunnerProperties properties, ObjectMapper objectMapper, HttpClient httpClient) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    /** GET /healthz */
    public HealthResult healthz() {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizedBaseUrl() + "/healthz"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json")
                    .GET();
            if (properties != null && StringUtils.hasText(properties.getApiToken())) {
                builder.header(HEADER_RUNNER_TOKEN, properties.getApiToken().strip());
            }
            HttpResponse<String> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return new HealthResult(false, null, null, null);
            }
            if (!StringUtils.hasText(response.body())) {
                return new HealthResult(true, null, null, null);
            }
            JsonNode json = unwrapData(objectMapper.readTree(response.body()));
            boolean ok = !json.has("ok") || json.path("ok").asBoolean(false);
            return new HealthResult(
                    ok,
                    firstText(json, "piVersion"),
                    firstInt(json, "activeRuns"),
                    firstInt(json, "maxConcurrent"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new HealthResult(false, null, null, null);
        } catch (Exception e) {
            return new HealthResult(false, null, null, null);
        }
    }

    /** 简写健康探测。 */
    public boolean health() {
        return healthz().ok();
    }

    /** POST /v1/runs（期望 202 Accepted）。 */
    public StartRunResult startRun(StartRunRequest req) {
        requireToken();
        if (req == null || !StringUtils.hasText(req.runId())) {
            throw new IllegalArgumentException("pi-runner runId 不能为空");
        }
        if (!StringUtils.hasText(req.repoUrl())) {
            throw new IllegalArgumentException("pi-runner repoUrl 不能为空");
        }
        if (!StringUtils.hasText(req.workBranch())) {
            throw new IllegalArgumentException("pi-runner workBranch 不能为空");
        }
        if (req.model() == null
                || !StringUtils.hasText(req.model().provider())
                || !StringUtils.hasText(req.model().id())
                || !StringUtils.hasText(req.model().baseUrl())
                || !StringUtils.hasText(req.model().apiKey())) {
            throw new IllegalArgumentException("pi-runner 模型配置不完整（provider/id/baseUrl/apiKey 必填）");
        }

        ObjectNode body = objectMapper.createObjectNode();
        body.put("runId", req.runId().strip());
        body.put("title", StringUtils.hasText(req.title()) ? req.title().strip() : "合拍编码任务 " + req.runId().strip());
        body.put("repoUrl", req.repoUrl().strip());
        body.put("baseBranch", StringUtils.hasText(req.baseBranch()) ? req.baseBranch().strip() : "main");
        body.put("workBranch", req.workBranch().strip());
        body.put("prompt", req.prompt() == null ? "" : req.prompt());
        body.put("systemPrompt", req.systemPrompt() == null ? "" : req.systemPrompt());
        if (StringUtils.hasText(req.workDir())) {
            body.put("workDir", req.workDir().strip());
        }
        if (StringUtils.hasText(req.testCommand())) {
            body.put("testCommand", req.testCommand().strip());
        }
        body.put("timeoutSeconds", Math.max(1L, req.timeoutSeconds()));

        ObjectNode modelNode = body.putObject("model");
        modelNode.put("provider", req.model().provider().strip());
        modelNode.put("id", req.model().id().strip());
        modelNode.put("baseUrl", req.model().baseUrl().strip());
        modelNode.put("apiKey", req.model().apiKey().strip());
        if (StringUtils.hasText(req.model().proxy())) {
            modelNode.put("proxy", req.model().proxy().strip());
        }

        body.put("gitPlatform", StringUtils.hasText(req.gitPlatform()) ? req.gitPlatform().strip() : "auto");

        if (req.gitAuth() != null && StringUtils.hasText(req.gitAuth().token())) {
            ObjectNode authNode = body.putObject("gitAuth");
            authNode.put("token", req.gitAuth().token().strip());
            if (StringUtils.hasText(req.gitAuth().username())) {
                authNode.put("username", req.gitAuth().username().strip());
            }
        }
        if (req.yunxiao() != null && StringUtils.hasText(req.yunxiao().token())) {
            ObjectNode yxNode = body.putObject("yunxiao");
            if (StringUtils.hasText(req.yunxiao().edition())) {
                yxNode.put("edition", req.yunxiao().edition().strip());
            }
            if (StringUtils.hasText(req.yunxiao().baseUrl())) {
                yxNode.put("baseUrl", req.yunxiao().baseUrl().strip());
            }
            if (StringUtils.hasText(req.yunxiao().organizationId())) {
                yxNode.put("organizationId", req.yunxiao().organizationId().strip());
            }
            yxNode.put("token", req.yunxiao().token().strip());
        }

        JsonNode json = sendJson("POST", "/v1/runs", body);
        String runnerRunId = firstText(json, "runnerRunId", "runner_run_id");
        if (!StringUtils.hasText(runnerRunId)) {
            throw new TransientPiRunnerException("pi-runner 启动任务未返回 runnerRunId");
        }
        return new StartRunResult(
                runnerRunId,
                firstText(json, "status"),
                firstText(json, "workBranch", "work_branch"));
    }

    /** GET /v1/runs/{runnerRunId} */
    public RunStatusResult getRun(String runnerRunId) {
        requireToken();
        if (!StringUtils.hasText(runnerRunId)) {
            throw new IllegalArgumentException("runnerRunId 不能为空");
        }
        String encoded = encodePathSegment(runnerRunId.strip());
        JsonNode json = sendJson("GET", "/v1/runs/" + encoded, null);

        String resolvedRunnerId = firstText(json, "runnerRunId", "runner_run_id");
        if (!StringUtils.hasText(resolvedRunnerId)) {
            resolvedRunnerId = runnerRunId.strip();
        }
        String mrUrl = LoopForgeClient.sanitizeHttpUrl(firstText(json, "mrUrl", "mr_url", "prUrl", "pullRequestUrl"));
        return new RunStatusResult(
                resolvedRunnerId,
                firstText(json, "runId", "run_id"),
                firstText(json, "status"),
                firstText(json, "workBranch", "work_branch"),
                firstText(json, "baseBranch", "base_branch"),
                firstText(json, "commitSha", "commit_sha"),
                mrUrl,
                firstText(json, "diffSummary", "diff_summary"),
                firstText(json, "testSummary", "test_summary"),
                firstText(json, "logsTail", "logs_tail"),
                firstText(json, "errorMessage", "error_message", "error"),
                firstLong(json, "durationMs", "duration_ms"),
                firstText(json, "startedAt", "started_at"),
                firstText(json, "finishedAt", "finished_at"));
    }

    /**
     * DELETE /v1/runs/{runnerRunId}
     *
     * @return {@code true} 表示远端已确认取消或目标不存在（404）；{@code false} 表示远端返回错误或网络异常。
     */
    public boolean cancelRun(String runnerRunId) {
        requireToken();
        if (!StringUtils.hasText(runnerRunId)) {
            return false;
        }
        String encoded = encodePathSegment(runnerRunId.strip());
        HttpRequest request = authorizedBuilder("/v1/runs/" + encoded)
                .DELETE()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if ((code >= 200 && code < 300) || code == 404) {
                return true;
            }
            log.warn("取消 pi-runner run={} 返回 HTTP {}", runnerRunId, code);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("取消 pi-runner run={} 被中断", runnerRunId);
            return false;
        } catch (IOException e) {
            log.warn("取消 pi-runner run={} 网络异常：{}", runnerRunId, sanitizeText(e.getMessage(), MAX_ERROR_BODY_CHARS));
            return false;
        }
    }

    /** 校验并规范化 baseUrl：必须是合法 http/https URI 且含非空 host。 */
    public String normalizedBaseUrl() {
        String base = properties == null ? null : properties.getBaseUrl();
        if (!StringUtils.hasText(base)) {
            throw new IllegalArgumentException("pi-runner baseUrl 未配置");
        }
        String trimmed = base.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("pi-runner baseUrl 非法：" + trimmed, e);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || !StringUtils.hasText(uri.getHost())) {
            throw new IllegalArgumentException("pi-runner baseUrl 必须为合法 http/https 地址（含主机名）");
        }
        return trimmed;
    }

    private JsonNode sendJson(String method, String path, ObjectNode body) {
        HttpRequest.Builder builder = authorizedBuilder(path)
                .header("Accept", "application/json");
        try {
            if ("POST".equals(method)) {
                String payload = body == null ? "{}" : objectMapper.writeValueAsString(body);
                builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            } else if ("GET".equals(method)) {
                builder.GET();
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if (code >= 400 && code < 500) {
                String detail = sanitizeText(response.body(), MAX_ERROR_BODY_CHARS);
                throw new ClientErrorException(code, "pi-runner 接口 " + method + " " + path
                        + " 返回 HTTP " + code + (detail.isEmpty() ? "" : "：" + detail));
            }
            if (code < 200 || code >= 300) {
                String detail = sanitizeText(response.body(), MAX_ERROR_BODY_CHARS);
                throw new TransientPiRunnerException("pi-runner 接口 " + method + " " + path
                        + " 返回 HTTP " + code + (detail.isEmpty() ? "" : "：" + detail));
            }
            if (!StringUtils.hasText(response.body())) {
                return objectMapper.createObjectNode();
            }
            return unwrapData(objectMapper.readTree(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransientPiRunnerException("调用 pi-runner 被中断", e);
        } catch (IOException e) {
            throw new TransientPiRunnerException("调用 pi-runner 网络异常："
                    + sanitizeText(e.getMessage(), MAX_ERROR_BODY_CHARS), e);
        }
    }

    private HttpRequest.Builder authorizedBuilder(String path) {
        String token = requireToken();
        return HttpRequest.newBuilder()
                .uri(URI.create(normalizedBaseUrl() + path))
                .timeout(REQUEST_TIMEOUT)
                .header(HEADER_RUNNER_TOKEN, token);
    }

    private String requireToken() {
        if (properties == null || !StringUtils.hasText(properties.getApiToken())) {
            throw new IllegalStateException("pi-runner API Token 未配置，已拒绝调用");
        }
        return properties.getApiToken().strip();
    }

    private static JsonNode unwrapData(JsonNode root) {
        if (root == null) {
            return null;
        }
        return root.has("data") && root.path("data").isObject() ? root.path("data") : root;
    }

    private static String encodePathSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** 对外文本脱敏并按长度截断，覆盖 Bearer/Basic/X-Runner-Token/apiKey/token/secret/password/authorization。 */
    public static String sanitizeText(String raw, int maxLength) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        String flat = raw.replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll("(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]+", "Bearer ***")
                .replaceAll("(?i)Basic\\s+[A-Za-z0-9._\\-+/=]+", "Basic ***")
                .replaceAll("(?i)(x-runner-token|api[_-]?key|token|secret|password)(\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"']?)[^\\s\"',;}\\\\]+",
                        "$1$2***")
                .replaceAll("(?i)(authorization)(\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"']?)(?!(?:Bearer|Basic)\\s+\\*{3})[^\\s\"',;}\\\\]+",
                        "$1$2***")
                .strip();
        return flat.length() > maxLength
                ? flat.substring(0, maxLength) + "…"
                : flat;
    }

    private static Integer firstInt(JsonNode node, String... keys) {
        Long v = firstLong(node, keys);
        return v == null ? null : v.intValue();
    }

    private static Long firstLong(JsonNode node, String... keys) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        for (String key : keys) {
            JsonNode child = node.path(key);
            if (!child.isMissingNode() && !child.isNull()) {
                if (child.isIntegralNumber()) {
                    long value = child.asLong();
                    if (value >= 0L) {
                        return value;
                    }
                } else if (child.isTextual() && StringUtils.hasText(child.asText())) {
                    try {
                        long value = Long.parseLong(child.asText().strip());
                        if (value >= 0L) {
                            return value;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        for (String key : keys) {
            JsonNode child = node.path(key);
            if (!child.isMissingNode() && !child.isNull()) {
                String value = child.asText();
                if (StringUtils.hasText(value)) {
                    return value.strip();
                }
            }
        }
        return null;
    }
}
