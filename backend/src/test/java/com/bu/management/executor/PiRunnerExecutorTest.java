package com.bu.management.executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.config.PiRunnerProperties;
import com.bu.management.config.YunxiaoRuntimeConfig;
import com.bu.management.integration.PiRunnerClient;
import com.bu.management.service.AiModelConfigService;
import com.bu.management.service.YunxiaoConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 内置 {@code pi-runner} 执行器与 HTTP 客户端单测：
 * - X-Runner-Token 鉴权与 fail-closed；
 * - healthz / startRun(202) / getRun / cancelRun 契约对齐；
 * - 模型管理动态解析（含 glm -> zhipu 归一）；
 * - GitHub PAT（credentialRef env > 默认 githubToken）与云效 Codeup 自动复用 YunxiaoConfigService；
 * - auto 平台不向未知仓库泄露云效令牌；
 * - 瞬时派发/轮询故障转 UNKNOWN，外层超时绝不调用 cancel；
 * - 分支白名单安全锁、mrUrl XSS 清洗与日志脱敏。
 */
class PiRunnerExecutorTest {

    private PiRunnerProperties properties;
    private ObjectMapper objectMapper;
    private HttpClient httpClient;
    private PiRunnerClient client;
    private AiModelConfigService aiModelConfigService;
    private YunxiaoConfigService yunxiaoConfigService;
    private Map<String, String> fakeEnv;
    private PiRunnerExecutor executor;

    @BeforeEach
    void setUp() {
        properties = new PiRunnerProperties();
        properties.setEnabled(true);
        properties.setBaseUrl("http://pi-runner:8791");
        properties.setApiToken("runner-secret-token");
        properties.setGithubToken("ghp-default-token");
        properties.setPollIntervalMs(50L);
        properties.setTimeoutSeconds(5L);

        objectMapper = new ObjectMapper();
        httpClient = mock(HttpClient.class);
        client = new PiRunnerClient(properties, objectMapper, httpClient);
        aiModelConfigService = mock(AiModelConfigService.class);
        yunxiaoConfigService = mock(YunxiaoConfigService.class);
        fakeEnv = new HashMap<>();

        when(aiModelConfigService.defaultModel()).thenReturn(Optional.of(
                new AiModelConfigService.ModelOption("glm", "glm-4.6", "GLM 4.6")));
        when(aiModelConfigService.resolveModelConfig("glm", "glm-4.6")).thenReturn(
                new AiModelConfigService.ModelConfig(
                        "https://open.bigmodel.cn/api/paas/v4", "glm-4.6", "sk-model-secret", "http://mihomo:7890"));

        executor = new PiRunnerExecutor(
                properties, client, objectMapper, aiModelConfigService, yunxiaoConfigService, fakeEnv::get);
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    @Test
    @DisplayName("Git 平台识别与 credentialRef 环境变量名归一化")
    void detectsGitPlatformAndNormalizesCredentialEnvName() {
        assertThat(PiRunnerExecutor.detectGitPlatform("https://github.com/org/repo.git")).isEqualTo("github");
        assertThat(PiRunnerExecutor.detectGitPlatform("https://codeup.aliyun.com/org/repo.git")).isEqualTo("yunxiao");
        assertThat(PiRunnerExecutor.detectGitPlatform("https://git.internal.example.com/org/repo.git")).isEqualTo("auto");
        assertThat(PiRunnerExecutor.detectGitPlatform("")).isEqualTo("auto");

        assertThat(PiRunnerExecutor.normalizeCredentialEnvName("github:superwork"))
                .isEqualTo("GIT_TOKEN_GITHUB_SUPERWORK");
        assertThat(PiRunnerExecutor.normalizeCredentialEnvName("  my-repo / prod  "))
                .isEqualTo("GIT_TOKEN_MY_REPO_PROD");
        assertThat(PiRunnerExecutor.normalizeCredentialEnvName("   ")).isNull();
    }

    @Test
    @DisplayName("token 缺失时 fail-closed 拒绝调用")
    void failClosedWhenRunnerTokenMissing() throws Exception {
        properties.setApiToken("");

        assertThatThrownBy(() -> client.startRun(new PiRunnerClient.StartRunRequest(
                "101", "t", "https://github.com/org/repo.git", "main", "ai/CT-1",
                "prompt", "sys", null, null, 600L,
                new PiRunnerClient.ModelConfig("zhipu", "glm-4.6", "https://llm.example.com", "sk-1", null),
                "github", new PiRunnerClient.GitAuth("ghp-1", "x-access-token"), null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Token 未配置");

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecOutcome outcome = executor
                .start(sampleRequest("https://github.com/org/repo.git", "ai/CT-1", null, null), sink)
                .await(Duration.ofSeconds(3));
        assertThat(outcome).isEqualTo(AgentExecutor.ExecOutcome.FAILED);
        assertThat(sink.finishSummary.get()).contains("Token 未配置");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("healthz 解析 ok/piVersion/activeRuns/maxConcurrent")
    void healthzParsesFields() throws Exception {
        HttpResponse<String> okResp = mockResponse(200,
                "{\"ok\":true,\"piVersion\":\"0.1.0\",\"activeRuns\":0,\"maxConcurrent\":1}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(okResp);

        PiRunnerClient.HealthResult res = client.healthz();
        assertThat(res.ok()).isTrue();
        assertThat(res.piVersion()).isEqualTo("0.1.0");
        assertThat(res.activeRuns()).isEqualTo(0);
        assertThat(res.maxConcurrent()).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("GitHub 完整生命周期：X-Runner-Token、glm->zhipu、credentialRef env 优先、结果脱敏")
    void githubFullLifecycleWithModelAndCredentialResolution() throws Exception {
        fakeEnv.put("GIT_TOKEN_GITHUB_SUPERWORK", "ghp-from-env");
        HttpResponse<String> startResp = mockResponse(202,
                "{\"runnerRunId\":\"prun-1\",\"status\":\"queued\",\"workBranch\":\"ai/CT-1\"}");
        HttpResponse<String> runningResp = mockResponse(200,
                "{\"runnerRunId\":\"prun-1\",\"runId\":\"101\",\"status\":\"running\"}");
        HttpResponse<String> doneResp = mockResponse(200,
                "{\"runnerRunId\":\"prun-1\",\"runId\":\"101\",\"status\":\"succeeded\","
                        + "\"workBranch\":\"ai/CT-1\",\"commitSha\":\"abc1234\","
                        + "\"mrUrl\":\"https://github.com/org/repo/pull/9\","
                        + "\"diffSummary\":\"2 files changed\","
                        + "\"testSummary\":\"15 passed\","
                        + "\"logsTail\":\"ok token=secret-log-tok\","
                        + "\"durationMs\":4321}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(startResp, runningResp, doneResp);

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecHandle handle = executor.start(
                sampleRequest("https://github.com/org/repo.git", "ai/CT-1", "github:superwork", "npm test"),
                sink);
        AgentExecutor.ExecOutcome outcome = handle.await(Duration.ofSeconds(5));

        assertThat(outcome).isEqualTo(AgentExecutor.ExecOutcome.OK);
        assertThat(handle.sessionId()).isEqualTo("prun-1");

        ArgumentCaptor<HttpRequest> reqCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient, org.mockito.Mockito.atLeastOnce())
                .send(reqCaptor.capture(), any(HttpResponse.BodyHandler.class));
        HttpRequest postReq = reqCaptor.getAllValues().get(0);
        assertThat(postReq.method()).isEqualTo("POST");
        assertThat(postReq.uri().toString()).endsWith("/v1/runs");
        assertThat(postReq.headers().firstValue(PiRunnerClient.HEADER_RUNNER_TOKEN))
                .contains("runner-secret-token");

        JsonNode body = objectMapper.readTree(readBody(postReq));
        assertThat(body.path("gitPlatform").asText()).isEqualTo("github");
        assertThat(body.path("testCommand").asText()).isEqualTo("npm test");
        assertThat(body.path("workDir").asText()).isEqualTo("backend");
        assertThat(body.path("model").path("provider").asText()).isEqualTo("zhipu");
        assertThat(body.path("model").path("id").asText()).isEqualTo("glm-4.6");
        assertThat(body.path("model").path("proxy").asText()).isEqualTo("http://mihomo:7890");
        assertThat(body.path("gitAuth").path("token").asText()).isEqualTo("ghp-from-env");
        assertThat(body.path("gitAuth").path("username").asText()).isEqualTo("x-access-token");
        assertThat(body.has("yunxiao")).isFalse();

        JsonNode emitted = objectMapper.readTree(sink.text.toString());
        assertThat(emitted.path("runnerRunId").asText()).isEqualTo("prun-1");
        assertThat(emitted.path("mrUrl").asText()).isEqualTo("https://github.com/org/repo/pull/9");
        assertThat(emitted.path("commitSha").asText()).isEqualTo("abc1234");
        assertThat(emitted.path("diffSummary").asText()).isEqualTo("2 files changed");
        assertThat(emitted.path("testSummary").asText()).isEqualTo("15 passed");
        assertThat(emitted.path("logsTail").asText())
                .doesNotContain("secret-log-tok")
                .contains("token=***");
        assertThat(emitted.path("durationMs").asLong()).isEqualTo(4321L);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("云效 Codeup 仓库自动复用 YunxiaoConfigService；auto 平台不泄露云效令牌")
    void yunxiaoRepoUsesYunxiaoConfigAndAutoDoesNotLeakIt() throws Exception {
        YunxiaoRuntimeConfig yxCfg = new YunxiaoRuntimeConfig(
                true, "center", "https://openapi-rdc.aliyuncs.com", "org-123", "yx-pat-secret",
                "PAGE", null, "OK", "ok");
        when(yunxiaoConfigService.getRuntimeConfig()).thenReturn(yxCfg);

        HttpResponse<String> startResp = mockResponse(202, "{\"runnerRunId\":\"prun-yx\",\"status\":\"queued\"}");
        HttpResponse<String> doneResp = mockResponse(200,
                "{\"runnerRunId\":\"prun-yx\",\"status\":\"succeeded\",\"mrUrl\":\"javascript:alert(1)\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(startResp, doneResp);

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecOutcome yxOut = executor.start(
                sampleRequest("https://codeup.aliyun.com/org/proj.git", "ai/CT-YX", null, null), sink)
                .await(Duration.ofSeconds(5));
        assertThat(yxOut).isEqualTo(AgentExecutor.ExecOutcome.OK);
        assertThat(objectMapper.readTree(sink.text.toString()).has("mrUrl")).isFalse();

        ArgumentCaptor<HttpRequest> reqCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient, org.mockito.Mockito.atLeastOnce())
                .send(reqCaptor.capture(), any(HttpResponse.BodyHandler.class));
        JsonNode yxBody = objectMapper.readTree(readBody(reqCaptor.getAllValues().get(0)));
        assertThat(yxBody.path("gitPlatform").asText()).isEqualTo("yunxiao");
        assertThat(yxBody.path("yunxiao").path("organizationId").asText()).isEqualTo("org-123");
        assertThat(yxBody.path("yunxiao").path("token").asText()).isEqualTo("yx-pat-secret");
        assertThat(yxBody.path("gitAuth").path("token").asText()).isEqualTo("yx-pat-secret");

        // auto 平台绝不透传 yunxiao 凭据
        HttpResponse<String> startResp2 = mockResponse(202, "{\"runnerRunId\":\"prun-auto\",\"status\":\"queued\"}");
        HttpResponse<String> doneResp2 = mockResponse(200, "{\"runnerRunId\":\"prun-auto\",\"status\":\"succeeded\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(startResp2, doneResp2);
        AgentExecutor.ExecOutcome autoOut = executor.start(
                sampleRequest("https://git.other.example.com/org/proj.git", "ai/CT-AUTO", null, null),
                new RecordingSink()).await(Duration.ofSeconds(5));
        assertThat(autoOut).isEqualTo(AgentExecutor.ExecOutcome.OK);

        ArgumentCaptor<HttpRequest> reqCaptor2 = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient, org.mockito.Mockito.atLeast(4))
                .send(reqCaptor2.capture(), any(HttpResponse.BodyHandler.class));
        JsonNode autoBody = objectMapper.readTree(readBody(reqCaptor2.getAllValues().get(2)));
        assertThat(autoBody.path("gitPlatform").asText()).isEqualTo("auto");
        assertThat(autoBody.has("yunxiao")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("派发网络异常与连续 3 次轮询异常均转 UNKNOWN，绝不误判为 FAILED")
    void transientDispatchAndPollErrorsReturnUnknown() throws Exception {
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new IOException("connection reset"));
        RecordingSink sink1 = new RecordingSink();
        AgentExecutor.ExecOutcome out1 = executor.start(
                sampleRequest("https://github.com/org/repo.git", "ai/CT-10", null, null), sink1)
                .await(Duration.ofSeconds(5));
        assertThat(out1).isEqualTo(AgentExecutor.ExecOutcome.UNKNOWN);
        assertThat(sink1.finishSummary.get()).contains("派发结果未知");

        HttpResponse<String> startResp = mockResponse(202, "{\"runnerRunId\":\"prun-11\",\"status\":\"queued\"}");
        HttpResponse<String> err503 = mockResponse(503, "busy X-Runner-Token=leak-me");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(startResp, err503, err503, err503);
        RecordingSink sink2 = new RecordingSink();
        AgentExecutor.ExecOutcome out2 = executor.start(
                sampleRequest("https://github.com/org/repo.git", "ai/CT-11", null, null), sink2)
                .await(Duration.ofSeconds(5));
        assertThat(out2).isEqualTo(AgentExecutor.ExecOutcome.UNKNOWN);
        assertThat(sink2.finishSummary.get())
                .contains("连续异常")
                .doesNotContain("leak-me");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("外层 await 超时仅停本地轮询返回 UNKNOWN，绝不调 DELETE cancelRun")
    void outerAwaitTimeoutDoesNotCancelRemoteRun() throws Exception {
        HttpResponse<String> startResp = mockResponse(202, "{\"runnerRunId\":\"prun-slow\",\"status\":\"queued\"}");
        HttpResponse<String> runningResp = mockResponse(200, "{\"runnerRunId\":\"prun-slow\",\"status\":\"running\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(startResp, runningResp);

        AgentExecutor.ExecHandle handle = executor.start(
                sampleRequest("https://github.com/org/repo.git", "ai/CT-SLOW", null, null),
                new RecordingSink());
        AgentExecutor.ExecOutcome out = handle.await(Duration.ofMillis(120));
        assertThat(out).isEqualTo(AgentExecutor.ExecOutcome.UNKNOWN);

        ArgumentCaptor<HttpRequest> reqCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient, org.mockito.Mockito.atLeastOnce())
                .send(reqCaptor.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(reqCaptor.getAllValues().stream().map(HttpRequest::method))
                .doesNotContain("DELETE");
    }

    @Test
    @DisplayName("分支安全锁复用：拒绝受保护分支与非 ai/ 分支，不发任何 HTTP 请求")
    void rejectsProtectedBranchWithoutCallingRunner() throws Exception {
        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecOutcome out = executor.start(
                sampleRequest("https://github.com/org/repo.git", "main", null, null), sink)
                .await(Duration.ofSeconds(3));
        assertThat(out).isEqualTo(AgentExecutor.ExecOutcome.FAILED);
        assertThat(sink.finishSummary.get()).contains("受保护分支");
        verify(httpClient, never()).send(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("cancelRun 调用 DELETE /v1/runs/{id} 且带 X-Runner-Token，区分 200/404 与 500")
    void cancelRunUsesDeleteEndpoint() throws Exception {
        HttpResponse<String> okResp = mockResponse(200, "{\"runnerRunId\":\"prun 1\",\"status\":\"cancelled\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(okResp);
        assertThat(client.cancelRun("prun 1")).isTrue();
        ArgumentCaptor<HttpRequest> reqCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(reqCaptor.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(reqCaptor.getValue().method()).isEqualTo("DELETE");
        assertThat(reqCaptor.getValue().uri().toString()).endsWith("/v1/runs/prun%201");
        assertThat(reqCaptor.getValue().headers().firstValue(PiRunnerClient.HEADER_RUNNER_TOKEN))
                .contains("runner-secret-token");

        HttpResponse<String> notFoundResp = mockResponse(404, "{}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(notFoundResp);
        assertThat(client.cancelRun("gone")).isTrue();

        HttpResponse<String> errResp = mockResponse(500, "err");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(errResp);
        assertThat(client.cancelRun("bad")).isFalse();
    }

    private static AgentExecutor.ExecRequest sampleRequest(
            String repoUrl, String workBranch, String credentialRef, String testCommand) {
        Map<String, String> env = new HashMap<>();
        env.put("repoUrl", repoUrl);
        env.put("baseBranch", "main");
        env.put("workBranch", workBranch);
        env.put("workDir", "backend");
        env.put("title", "实现 pi-runner");
        if (credentialRef != null) {
            env.put("credentialRef", credentialRef);
        }
        if (testCommand != null) {
            env.put("testCommand", testCommand);
        }
        return new AgentExecutor.ExecRequest(
                "101", "201", 1, 5L, 11L, "sys", "按方案编码", null, List.of(), env);
    }

    private static String readBody(HttpRequest request) throws Exception {
        StringBuilder bodyBuilder = new StringBuilder();
        CountDownLatch latch = new CountDownLatch(1);
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                bodyBuilder.append(new String(bytes, StandardCharsets.UTF_8));
            }
            @Override public void onError(Throwable t) { latch.countDown(); }
            @Override public void onComplete() { latch.countDown(); }
        });
        assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
        return bodyBuilder.toString();
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> mockResponse(int status, String body) {
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(status);
        when(resp.body()).thenReturn(body);
        return resp;
    }

    private static class RecordingSink implements AgentExecutor.ExecSink {
        final StringBuilder text = new StringBuilder();
        final AtomicReference<String> finishSummary = new AtomicReference<>("");

        @Override public void onSession(String executorSessionId) {}
        @Override public void onText(String delta) { text.append(delta); }
        @Override public void onThinking(String delta) {}
        @Override public void onToolCall(String callId, String toolName, String argsJson) {}
        @Override public void onToolResult(String callId, String resultJson, boolean isError) {}
        @Override public void onFinish(AgentExecutor.ExecOutcome outcome, String summary) {
            finishSummary.set(summary);
        }
    }
}
