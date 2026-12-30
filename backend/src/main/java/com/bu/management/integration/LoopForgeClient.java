package com.bu.management.integration;

import com.bu.management.config.LoopForgeProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * LoopForge v0.4.6 OpenAPI 客户端（L3 云端编码执行器传输层）。
 *
 * <p>严格 fail-closed：未配置 {@code apiToken} 一律拒绝发请求；日志绝不输出 token；
 * 区分确定性 4xx 错误（{@link ClientErrorException}）与瞬时网络/5xx 故障（{@link TransientLoopForgeException}）；
 * 不提供任何合并 PR/MR 接口——严禁自动合并主干。
 */
@Slf4j
@Component
public class LoopForgeClient {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private static final int MAX_ERROR_BODY_CHARS = 200;

    private final LoopForgeProperties properties;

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
    public static class TransientLoopForgeException extends IllegalStateException {
        public TransientLoopForgeException(String message) {
            super(message);
        }

        public TransientLoopForgeException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @Autowired
    public LoopForgeClient(LoopForgeProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build());
    }

    public LoopForgeClient(LoopForgeProperties properties, ObjectMapper objectMapper,
                           HttpClient httpClient) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    public record CreateIssueRequest(
            String projectId,
            String title,
            String description,
            List<String> repositoryIds,
            String workflowId,
            String baseBranch,
            String workBranch) {
    }

    public record IssueResult(String issueId, String title, String status) {
    }

    public record DispatchResult(String taskId, String runId, String status) {
    }

    public record RunStatusResult(
            String runId,
            String status,
            String workBranch,
            String mrUrl,
            String commitSha,
            String testSummary,
            String summary,
            String errorMessage,
            String logsUrl,
            Long durationMs,
            String checksSummary) {

        /** 向后兼容旧 8 参构造。 */
        public RunStatusResult(
                String runId,
                String status,
                String workBranch,
                String mrUrl,
                String commitSha,
                String testSummary,
                String summary,
                String errorMessage) {
            this(runId, status, workBranch, mrUrl, commitSha, testSummary, summary, errorMessage,
                    null, null, null);
        }
    }

    /** POST /api/issues（对齐 LoopForge v0.4.6：baseBranch + repositoryBranches） */
    public IssueResult createIssue(CreateIssueRequest req) {
        requireToken();
        if (req == null || !StringUtils.hasText(req.projectId())) {
            throw new IllegalArgumentException("LoopForge projectId 不能为空");
        }
        if (!StringUtils.hasText(req.title())) {
            throw new IllegalArgumentException("LoopForge 任务标题不能为空");
        }
        if (req.repositoryIds() == null || req.repositoryIds().isEmpty()) {
            throw new IllegalArgumentException("LoopForge repositoryIds 不能为空");
        }
        ObjectNode body = objectMapper.createObjectNode();
        body.put("projectId", req.projectId().strip());
        body.put("title", req.title().strip());
        body.put("description", req.description() == null ? "" : req.description());
        // 安全默认值：要求远端创建草稿 PR/MR（符合禁止自动合码原则）；
        // 若 LoopForge v0.4.6 忽略该字段，仍由 workflow 配置兜底。
        body.put("draft", true);
        ArrayNode repos = body.putArray("repositoryIds");
        String firstRepoId = null;
        for (String repoId : req.repositoryIds()) {
            if (StringUtils.hasText(repoId)) {
                String trimmed = repoId.strip();
                repos.add(trimmed);
                if (firstRepoId == null) {
                    firstRepoId = trimmed;
                }
            }
        }
        if (StringUtils.hasText(req.workflowId())) {
            body.put("workflowId", req.workflowId().strip());
        }
        if (StringUtils.hasText(req.baseBranch())) {
            body.put("baseBranch", req.baseBranch().strip());
        }
        if (StringUtils.hasText(req.workBranch()) && firstRepoId != null) {
            ObjectNode repoBranches = body.putObject("repositoryBranches");
            repoBranches.put(firstRepoId, req.workBranch().strip());
        }

        JsonNode json = sendJson("POST", "/api/issues", body);
        String issueId = firstText(json, "id", "issueId");
        if (!StringUtils.hasText(issueId)) {
            throw new TransientLoopForgeException("LoopForge 创建任务未返回 issueId");
        }
        return new IssueResult(issueId, firstText(json, "title"), firstText(json, "status"));
    }

    /** POST /api/issues/{issueId}/dispatch */
    public DispatchResult dispatchIssue(String issueId) {
        return dispatchIssue(issueId, null);
    }

    /** POST /api/issues/{issueId}/dispatch（支持按需透传 workflowId） */
    public DispatchResult dispatchIssue(String issueId, String workflowId) {
        requireToken();
        if (!StringUtils.hasText(issueId)) {
            throw new IllegalArgumentException("issueId 不能为空");
        }
        ObjectNode body = objectMapper.createObjectNode();
        if (StringUtils.hasText(workflowId)) {
            body.put("workflowId", workflowId.strip());
        }
        String encoded = encodePathSegment(issueId.strip());
        JsonNode json = sendJson("POST", "/api/issues/" + encoded + "/dispatch", body);
        String runId = firstText(json, "runId", "run_id");
        if (!StringUtils.hasText(runId) && json.has("run")) {
            runId = firstText(json.path("run"), "id", "runId");
        }
        if (!StringUtils.hasText(runId)) {
            throw new TransientLoopForgeException("LoopForge 派发任务未返回 runId");
        }
        String taskId = firstText(json, "id", "taskId");
        String status = firstText(json, "status");
        return new DispatchResult(taskId, runId, status);
    }

    /** GET /api/runs/{runId} */
    public RunStatusResult getRun(String runId) {
        requireToken();
        if (!StringUtils.hasText(runId)) {
            throw new IllegalArgumentException("runId 不能为空");
        }
        String encoded = encodePathSegment(runId.strip());
        JsonNode json = sendJson("GET", "/api/runs/" + encoded, null);

        String status = firstText(json, "status");
        String workBranch = firstText(json.path("repository"), "workBranch", "work_branch", "branch");
        if (!StringUtils.hasText(workBranch)) {
            workBranch = firstText(json, "workBranch", "work_branch", "branch");
        }
        String mrUrl = extractMrUrl(json);
        String commitSha = firstText(json, "commitSha", "commit_sha", "headSha");
        if (!StringUtils.hasText(commitSha)) {
            commitSha = firstText(json.path("repository"), "commitSha", "commit_sha", "headSha");
        }
        String testSummary = firstText(json, "testSummary", "test_summary");
        String summary = firstText(json, "summary", "message");
        String errorMessage = firstText(json, "error", "errorMessage", "error_message");
        String logsUrl = sanitizeHttpUrl(firstText(json, "logsUrl", "logs_url", "logUrl", "log_url"));
        Long durationMs = firstLong(json, "durationMs", "duration_ms");
        String checksSummary = firstText(json, "checksSummary", "checks_summary");

        if (json.has("artifacts") && json.path("artifacts").isArray()) {
            for (JsonNode artifact : json.path("artifacts")) {
                if (!StringUtils.hasText(mrUrl)) {
                    mrUrl = sanitizeHttpUrl(firstText(artifact, "mrUrl", "prUrl", "pullRequestUrl", "url"));
                }
                if (!StringUtils.hasText(commitSha)) {
                    commitSha = firstText(artifact, "commitSha", "commit_sha", "sha");
                }
                if (!StringUtils.hasText(testSummary)) {
                    testSummary = firstText(artifact, "testSummary", "test_summary");
                }
                if (!StringUtils.hasText(logsUrl)) {
                    logsUrl = sanitizeHttpUrl(firstText(artifact, "logsUrl", "logs_url", "logUrl", "log_url"));
                }
                if (!StringUtils.hasText(checksSummary)) {
                    checksSummary = firstText(artifact, "checksSummary", "checks_summary");
                }
            }
        }
        return new RunStatusResult(runId, status, workBranch, mrUrl, commitSha,
                testSummary, summary, errorMessage, logsUrl, durationMs, checksSummary);
    }

    /**
     * DELETE /api/runs/{runId}
     *
     * @return {@code true} 表示远端已确认取消或目标不存在（404）；{@code false} 表示远端返回错误或网络异常，
     *     调用方不得静默吞掉未确认状态。
     */
    public boolean cancelRun(String runId) {
        requireToken();
        if (!StringUtils.hasText(runId)) {
            return false;
        }
        String encoded = encodePathSegment(runId.strip());
        HttpRequest request = authorizedBuilder("/api/runs/" + encoded)
                .DELETE()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if ((code >= 200 && code < 300) || code == 404) {
                return true;
            }
            log.warn("取消 LoopForge run={} 返回 HTTP {}", runId, code);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("取消 LoopForge run={} 被中断", runId);
            return false;
        } catch (IOException e) {
            log.warn("取消 LoopForge run={} 网络异常：{}", runId, e.getMessage());
            return false;
        }
    }

    /** GET /api/health */
    public boolean health() {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizedBaseUrl() + "/api/health"))
                    .timeout(Duration.ofSeconds(5))
                    .GET();
            if (StringUtils.hasText(properties.getApiToken())) {
                builder.header("Authorization", "Bearer " + properties.getApiToken().strip());
            }
            HttpResponse<String> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** 校验并规范化 baseUrl：必须是合法 http/https URI 且含非空 host。 */
    public String normalizedBaseUrl() {
        String base = properties == null ? null : properties.getBaseUrl();
        if (!StringUtils.hasText(base)) {
            throw new IllegalArgumentException("LoopForge baseUrl 未配置");
        }
        String trimmed = base.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("LoopForge baseUrl 非法：" + trimmed, e);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || !StringUtils.hasText(uri.getHost())) {
            throw new IllegalArgumentException("LoopForge baseUrl 必须为合法 http/https 地址（含主机名）");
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
                String detail = sanitizeErrorBody(response.body());
                throw new ClientErrorException(code, "LoopForge 接口 " + method + " " + path
                        + " 返回 HTTP " + code + (detail.isEmpty() ? "" : "：" + detail));
            }
            if (code < 200 || code >= 300) {
                String detail = sanitizeErrorBody(response.body());
                throw new TransientLoopForgeException("LoopForge 接口 " + method + " " + path
                        + " 返回 HTTP " + code + (detail.isEmpty() ? "" : "：" + detail));
            }
            if (!StringUtils.hasText(response.body())) {
                return objectMapper.createObjectNode();
            }
            JsonNode root = objectMapper.readTree(response.body());
            return root.has("data") && root.path("data").isObject() ? root.path("data") : root;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransientLoopForgeException("调用 LoopForge 被中断", e);
        } catch (IOException e) {
            throw new TransientLoopForgeException("调用 LoopForge 网络异常：" + e.getMessage(), e);
        }
    }

    private HttpRequest.Builder authorizedBuilder(String path) {
        String token = requireToken();
        return HttpRequest.newBuilder()
                .uri(URI.create(normalizedBaseUrl() + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + token);
    }

    private String requireToken() {
        if (properties == null || !StringUtils.hasText(properties.getApiToken())) {
            throw new IllegalStateException("LoopForge API Token 未配置，已拒绝调用");
        }
        return properties.getApiToken().strip();
    }

    private static String encodePathSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String sanitizeErrorBody(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        String flat = raw.replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll("(?i)Bearer\\s+[A-Za-z0-9._-]+", "Bearer ***")
                .strip();
        return flat.length() > MAX_ERROR_BODY_CHARS
                ? flat.substring(0, MAX_ERROR_BODY_CHARS) + "…"
                : flat;
    }

    private static String extractMrUrl(JsonNode json) {
        String direct = sanitizeHttpUrl(firstText(json, "mrUrl", "prUrl", "pullRequestUrl", "mergeRequestUrl"));
        if (StringUtils.hasText(direct)) {
            return direct;
        }
        String fromRepo = sanitizeHttpUrl(firstText(json.path("repository"),
                "mrUrl", "prUrl", "pullRequestUrl", "mergeRequestUrl"));
        if (StringUtils.hasText(fromRepo)) {
            return fromRepo;
        }
        return sanitizeHttpUrl(firstText(json.path("pullRequest"), "url", "htmlUrl", "webUrl"));
    }

    /** 仅放行合法 http/https URI，防止 javascript:/data: 等存储型 XSS 链接入库。 */
    static String sanitizeHttpUrl(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String trimmed = raw.strip();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || !StringUtils.hasText(uri.getHost())) {
                return null;
            }
            return trimmed;
        } catch (IllegalArgumentException e) {
            return null;
        }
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
