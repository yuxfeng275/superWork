package com.bu.management.executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bu.management.config.LoopForgeProperties;
import com.bu.management.integration.LoopForgeClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * LoopForge L3 执行器与客户端单测：
 * 分支白名单安全锁、baseUrl 校验、token 缺失 fail-closed、201 + repositoryBranches 契约、
 * javascript: mrUrl 清洗、瞬时轮询/派发失败转 UNKNOWN、超时 UNKNOWN 与取消健壮性。
 */
class LoopForgeExecutorTest {

    private LoopForgeProperties properties;
    private ObjectMapper objectMapper;
    private HttpClient httpClient;
    private LoopForgeClient client;
    private LoopForgeExecutor executor;

    @BeforeEach
    void setUp() {
        properties = new LoopForgeProperties();
        properties.setEnabled(true);
        properties.setBaseUrl("http://127.0.0.1:8090");
        properties.setApiToken("lf-test-token");
        properties.setPollIntervalMs(50L);
        properties.setTimeoutSeconds(5L);

        objectMapper = new ObjectMapper();
        httpClient = mock(HttpClient.class);
        client = new LoopForgeClient(properties, objectMapper, httpClient);
        executor = new LoopForgeExecutor(properties, client, objectMapper);
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    @Test
    @DisplayName("分支安全锁：严格白名单校验 workBranch 与 baseBranch，拒绝受保护分支与注入字符")
    void branchSafetyLock() {
        assertThat(LoopForgeExecutor.validateWorkBranch("ai/CT-20261230-001"))
                .isEqualTo("ai/CT-20261230-001");
        assertThat(LoopForgeExecutor.validateBaseBranch("master")).isEqualTo("master");

        assertThatThrownBy(() -> LoopForgeExecutor.validateWorkBranch("main"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("受保护分支");
        assertThatThrownBy(() -> LoopForgeExecutor.validateWorkBranch("master"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("受保护分支");
        assertThatThrownBy(() -> LoopForgeExecutor.validateWorkBranch("release/v1.0"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("受保护分支");
        assertThatThrownBy(() -> LoopForgeExecutor.validateWorkBranch("feature/foo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ai/");
        assertThatThrownBy(() -> LoopForgeExecutor.validateWorkBranch("ai/foo..bar"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoopForgeExecutor.validateWorkBranch("ai/foo.lock"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoopForgeExecutor.validateWorkBranch("ai/foo//bar"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoopForgeExecutor.validateBaseBranch("main;rm -rf /"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("baseUrl 校验：拒绝非 http/https 或无主机名地址")
    void validatesBaseUrl() {
        properties.setBaseUrl("ftp://127.0.0.1:8090");
        assertThatThrownBy(() -> client.normalizedBaseUrl())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("http/https");

        properties.setBaseUrl("http:///no-host");
        assertThatThrownBy(() -> client.normalizedBaseUrl())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("token 缺失时 fail-closed 拒绝调用")
    void failClosedWhenTokenMissing() throws Exception {
        properties.setApiToken("");

        assertThatThrownBy(() -> client.createIssue(new LoopForgeClient.CreateIssueRequest(
                "proj-1", "t", "d", List.of("repo-1"), null, "main", "ai/CT-1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Token 未配置");

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecHandle handle = executor.start(sampleRequest("ai/CT-1"), sink);
        assertThat(handle.await(Duration.ofSeconds(3))).isEqualTo(AgentExecutor.ExecOutcome.FAILED);
        assertThat(sink.finishSummary.get()).contains("Token 未配置");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("完整路径：createIssue(201 + repositoryBranches) -> dispatch -> poll(succeeded) 并清洗非法 mrUrl")
    void fullLifecycleSuccessAndSanitizesMrUrl() throws Exception {
        HttpResponse<String> issueResp = mockResponse(201, "{\"id\":\"iss-1\",\"title\":\"fix\",\"status\":\"open\"}");
        HttpResponse<String> dispatchResp = mockResponse(201, "{\"id\":\"task-1\",\"runId\":\"run-1\",\"status\":\"queued\"}");
        HttpResponse<String> runningResp = mockResponse(200, "{\"id\":\"run-1\",\"status\":\"running\"}");
        HttpResponse<String> doneResp = mockResponse(200,
                "{\"id\":\"run-1\",\"status\":\"succeeded\",\"repository\":{\"workBranch\":\"ai/CT-1\"},"
                        + "\"mrUrl\":\"https://git.example.com/pr/42\",\"commitSha\":\"abc1234\","
                        + "\"testSummary\":\"12 passed\"}");

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(issueResp, dispatchResp, runningResp, doneResp);

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecHandle handle = executor.start(sampleRequest("ai/CT-1"), sink);
        AgentExecutor.ExecOutcome outcome = handle.await(Duration.ofSeconds(5));

        assertThat(outcome).isEqualTo(AgentExecutor.ExecOutcome.OK);
        assertThat(handle.sessionId()).isEqualTo("run-1");
        assertThat(sink.text.toString())
                .contains("\"mrUrl\":\"https://git.example.com/pr/42\"")
                .contains("\"commitSha\":\"abc1234\"")
                .contains("\"testSummary\":\"12 passed\"");

        // 验证 javascript: 恶意链接被清洗置空
        HttpResponse<String> xssResp = mockResponse(200,
                "{\"id\":\"run-xss\",\"status\":\"succeeded\",\"mrUrl\":\"javascript:alert(1)\","
                        + "\"logsUrl\":\"javascript:alert(2)\",\"durationMs\":4200,\"checksSummary\":\"3/3 passed\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(xssResp);
        LoopForgeClient.RunStatusResult xssResult = client.getRun("run-xss");
        assertThat(xssResult.mrUrl()).isNull();
        assertThat(xssResult.logsUrl()).isNull();
        assertThat(xssResult.durationMs()).isEqualTo(4200L);
        assertThat(xssResult.checksSummary()).isEqualTo("3/3 passed");

        // 合法 logsUrl 保留
        HttpResponse<String> logsResp = mockResponse(200,
                "{\"id\":\"run-logs\",\"status\":\"succeeded\",\"logsUrl\":\"https://ci.example.com/logs/99\","
                        + "\"duration_ms\":\"1500\",\"checks_summary\":\"ok\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(logsResp);
        LoopForgeClient.RunStatusResult logsResult = client.getRun("run-logs");
        assertThat(logsResult.logsUrl()).isEqualTo("https://ci.example.com/logs/99");
        assertThat(logsResult.durationMs()).isEqualTo(1500L);
        assertThat(logsResult.checksSummary()).isEqualTo("ok");

        // 向后兼容 8 参构造
        LoopForgeClient.RunStatusResult compat = new LoopForgeClient.RunStatusResult(
                "r-compat", "succeeded", "ai/c", null, null, null, null, null);
        assertThat(compat.logsUrl()).isNull();
        assertThat(compat.durationMs()).isNull();
        assertThat(compat.checksSummary()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("createIssue 默认显式传 draft=true")
    void createIssueSendsDraftTrue() throws Exception {
        HttpResponse<String> issueResp = mockResponse(201, "{\"id\":\"iss-draft\",\"title\":\"t\",\"status\":\"open\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(issueResp);

        client.createIssue(new LoopForgeClient.CreateIssueRequest(
                "proj-1", "t", "d", List.of("repo-1"), null, "main", "ai/CT-draft"));

        ArgumentCaptor<HttpRequest> reqCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(reqCaptor.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(reqCaptor.getValue().bodyPublisher()).isPresent();
        StringBuilder bodyBuilder = new StringBuilder();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        reqCaptor.getValue().bodyPublisher().get().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(java.nio.ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                bodyBuilder.append(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            }
            @Override public void onError(Throwable t) { latch.countDown(); }
            @Override public void onComplete() { latch.countDown(); }
        });
        assertThat(latch.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(objectMapper.readTree(bodyBuilder.toString()).path("draft").asBoolean()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("轮询连续瞬时 503/IO 异常转 UNKNOWN，绝不误判为 FAILED")
    void transientPollFailuresReturnUnknown() throws Exception {
        HttpResponse<String> issueResp = mockResponse(201, "{\"id\":\"iss-5\"}");
        HttpResponse<String> dispatchResp = mockResponse(200, "{\"runId\":\"run-5\"}");
        HttpResponse<String> err503 = mockResponse(503, "service unavailable");

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(issueResp, dispatchResp, err503, err503, err503);

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecOutcome outcome = executor.start(sampleRequest("ai/CT-5"), sink)
                .await(Duration.ofSeconds(5));

        assertThat(outcome).isEqualTo(AgentExecutor.ExecOutcome.UNKNOWN);
        assertThat(sink.finishSummary.get()).contains("连续异常");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("dispatch 阶段网络异常转 UNKNOWN，不误判为 FAILED")
    void dispatchNetworkErrorReturnsUnknown() throws Exception {
        HttpResponse<String> issueResp = mockResponse(201, "{\"id\":\"iss-6\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(issueResp)
                .thenThrow(new IOException("read timed out"));

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecOutcome outcome = executor.start(sampleRequest("ai/CT-6"), sink)
                .await(Duration.ofSeconds(5));

        assertThat(outcome).isEqualTo(AgentExecutor.ExecOutcome.UNKNOWN);
        assertThat(sink.finishSummary.get()).contains("派发结果未知");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("远端执行失败时返回 FAILED 并携带错误信息")
    void remoteFailureReturnsFailed() throws Exception {
        HttpResponse<String> issueResp = mockResponse(201, "{\"id\":\"iss-2\"}");
        HttpResponse<String> dispatchResp = mockResponse(200, "{\"runId\":\"run-2\"}");
        HttpResponse<String> failedResp = mockResponse(200,
                "{\"id\":\"run-2\",\"status\":\"failed\",\"errorMessage\":\"mvn test failed\"}");

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(issueResp, dispatchResp, failedResp);

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecOutcome outcome = executor.start(sampleRequest("ai/CT-2"), sink)
                .await(Duration.ofSeconds(5));

        assertThat(outcome).isEqualTo(AgentExecutor.ExecOutcome.FAILED);
        assertThat(sink.finishSummary.get()).contains("mvn test failed");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("轮询超时（含 waiting 状态）返回 UNKNOWN，绝不误判为 FAILED")
    void timeoutReturnsUnknown() throws Exception {
        properties.setTimeoutSeconds(1L);
        properties.setPollIntervalMs(200L);
        HttpResponse<String> issueResp = mockResponse(201, "{\"id\":\"iss-3\"}");
        HttpResponse<String> dispatchResp = mockResponse(200, "{\"runId\":\"run-3\"}");
        HttpResponse<String> waitingResp = mockResponse(200, "{\"id\":\"run-3\",\"status\":\"waiting\"}");

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(issueResp, dispatchResp, waitingResp);

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecOutcome outcome = executor.start(sampleRequest("ai/CT-3"), sink)
                .await(Duration.ofSeconds(5));

        assertThat(outcome).isEqualTo(AgentExecutor.ExecOutcome.UNKNOWN);
        assertThat(sink.finishSummary.get()).contains("超时").contains("waiting");
        assertThat(sink.text.toString())
                .contains("\"loopforgeIssueId\":\"iss-3\"")
                .contains("\"loopforgeRunId\":\"run-3\"")
                .contains("\"branch\":\"ai/CT-3\"")
                .contains("\"status\":\"unknown\"");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("取消时调用 DELETE /api/runs/{runId} 并正确编码路径参数，区分成功/404 与 5xx/IO 失败")
    void cancelCallsDeleteRun() throws Exception {
        HttpResponse<String> okResp = mockResponse(200, "{}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(okResp);

        assertThat(client.cancelRun("run 99")).isTrue();
        ArgumentCaptor<HttpRequest> reqCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(reqCaptor.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(reqCaptor.getValue().uri().toString()).endsWith("/api/runs/run%2099");

        HttpResponse<String> notFoundResp = mockResponse(404, "{}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(notFoundResp);
        assertThat(client.cancelRun("run-gone")).isTrue();

        HttpResponse<String> errResp = mockResponse(500, "boom");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(errResp);
        assertThat(client.cancelRun("run-err")).isFalse();

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new IOException("connection reset"));
        assertThat(client.cancelRun("run-io")).isFalse();
    }

    private static AgentExecutor.ExecRequest sampleRequest(String workBranch) {
        return new AgentExecutor.ExecRequest(
                "101", "201", 1, 5L, 11L,
                "sys", "实现双轨 P0", null, List.of(),
                Map.of(
                        "loopforgeProjectId", "lf-proj-1",
                        "loopforgeRepositoryId", "lf-repo-1",
                        "baseBranch", "main",
                        "workBranch", workBranch,
                        "title", "双轨 P0"));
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
