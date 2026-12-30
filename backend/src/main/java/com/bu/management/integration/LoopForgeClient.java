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
 * <p>严格 fail-closed：未配置 {@code apiToken} 一律拒绝发请求；日志绝不输出 token。
 * 不提供任何合并 PR/MR 接口——严禁自动合并主干。
 */
@Slf4j
@Component
public class LoopForgeClient {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final LoopForgeProperties properties;

    private final ObjectMapper objectMapper;

    private final HttpClient httpClient;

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
            String errorMessage) {
    }

    /** POST /api/issues */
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
        ArrayNode repos = body.putArray("repositoryIds");
        for (String repoId : req.repositoryIds()) {
            if (StringUtils.hasText(repoId)) {
                repos.add(repoId.strip());
            }
        }
        if (StringUtils.hasText(req.workflowId())) {
            body.put("workflowId", req.workflowId().strip());
        }
        if (StringUtils.hasText(req.baseBranch())) {
            body.put("baseBranch", req.baseBranch().strip());
        }
        if (StringUtils.hasText(req.workBranch())) {
            body.put("workBranch", req.workBranch().strip());
        }

        JsonNode json = sendJson("POST", "/api/issues", body);
        String issueId = firstText(json, "id", "issueId");
        if (!StringUtils.hasText(issueId)) {
            throw new IllegalStateException("LoopForge 创建任务未返回 issueId");
        }
        return new IssueResult(issueId, firstText(json, "title"), firstText(json, "status"));
    }

    /** POST /api/issues/{issueId}/dispatch */
    public DispatchResult dispatchIssue(String issueId) {
        requireToken();
        if (!StringUtils.hasText(issueId)) {
            throw new IllegalArgumentException("issueId 不能为空");
        }
        String encoded = URLEncoder.encode(issueId.strip(), StandardCharsets.UTF_8);
        JsonNode json = sendJson("POST", "/api/issues/" + encoded + "/dispatch", null);
        String runId = firstText(json, "runId", "run_id");
        if (!StringUtils.hasText(runId) && json.has("run")) {
            runId = firstText(json.path("run"), "id", "runId");
        }
        if (!StringUtils.hasText(runId)) {
            throw new IllegalStateException("LoopForge 派发任务未返回 runId");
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
        String encoded = URLEncoder.encode(runId.strip(), StandardCharsets.UTF_8);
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

        if (json.has("artifacts") && json.path("artifacts").isArray()) {
            for (JsonNode artifact : json.path("artifacts")) {
                if (!StringUtils.hasText(mrUrl)) {
                    mrUrl = firstText(artifact, "mrUrl", "prUrl", "pullRequestUrl", "url");
                }
                if (!StringUtils.hasText(commitSha)) {
                    commitSha = firstText(artifact, "commitSha", "commit_sha", "sha");
                }
                if (!StringUtils.hasText(testSummary)) {
                    testSummary = firstText(artifact, "testSummary", "test_summary");
                }
            }
        }
        return new RunStatusResult(runId, status, workBranch, mrUrl, commitSha,
                testSummary, summary, errorMessage);
    }

    /** DELETE /api/runs/{runId} */
    public void cancelRun(String runId) {
        requireToken();
        if (!StringUtils.hasText(runId)) {
            return;
        }
        String encoded = URLEncoder.encode(runId.strip(), StandardCharsets.UTF_8);
        HttpRequest request = authorizedBuilder("/api/runs/" + encoded)
                .DELETE()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 400 && response.statusCode() != 404) {
                log.warn("取消 LoopForge run={} 返回 HTTP {}", runId, response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("取消 LoopForge run={} 被中断", runId);
        } catch (IOException e) {
            log.warn("取消 LoopForge run={} 网络异常：{}", runId, e.getMessage());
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
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("LoopForge 接口 " + method + " " + path
                        + " 返回 HTTP " + code);
            }
            if (!StringUtils.hasText(response.body())) {
                return objectMapper.createObjectNode();
            }
            JsonNode root = objectMapper.readTree(response.body());
            return root.has("data") && root.path("data").isObject() ? root.path("data") : root;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("调用 LoopForge 被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("调用 LoopForge 失败：" + e.getMessage(), e);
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

    private String normalizedBaseUrl() {
        String base = properties == null ? null : properties.getBaseUrl();
        if (!StringUtils.hasText(base)) {
            throw new IllegalStateException("LoopForge baseUrl 未配置");
        }
        String trimmed = base.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String extractMrUrl(JsonNode json) {
        String direct = firstText(json, "mrUrl", "prUrl", "pullRequestUrl", "mergeRequestUrl");
        if (StringUtils.hasText(direct)) {
            return direct;
        }
        String fromRepo = firstText(json.path("repository"),
                "mrUrl", "prUrl", "pullRequestUrl", "mergeRequestUrl");
        if (StringUtils.hasText(fromRepo)) {
            return fromRepo;
        }
        return firstText(json.path("pullRequest"), "url", "htmlUrl", "webUrl");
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
