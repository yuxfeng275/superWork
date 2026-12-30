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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LoopForge L3 执行器与客户端单测：分支安全锁、token 缺失 fail-closed、创建→派发→轮询成功/失败/超时 UNKNOWN/取消。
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

    @Test
    @DisplayName("分支安全锁：拒绝 main/master/release/* 及非 ai/ 前缀，允许 ai/<runNo>")
    void branchSafetyLock() {
        assertThat(LoopForgeExecutor.validateWorkBranch("ai/CT-20261230-001"))
                .isEqualTo("ai/CT-20261230-001");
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
    @DisplayName("完整路径：createIssue -> dispatch -> poll(running -> succeeded) 回传 MR 与提交号")
    void fullLifecycleSuccess() throws Exception {
        HttpResponse<String> issueResp = mockResponse(200, "{\"id\":\"iss-1\",\"title\":\"fix\",\"status\":\"open\"}");
        HttpResponse<String> dispatchResp = mockResponse(200, "{\"id\":\"task-1\",\"runId\":\"run-1\",\"status\":\"queued\"}");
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
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("远端执行失败时返回 FAILED 并携带错误信息")
    void remoteFailureReturnsFailed() throws Exception {
        HttpResponse<String> issueResp = mockResponse(200, "{\"id\":\"iss-2\"}");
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
    @DisplayName("轮询超时返回 UNKNOWN，绝不误判为 FAILED")
    void timeoutReturnsUnknown() throws Exception {
        properties.setTimeoutSeconds(1L);
        properties.setPollIntervalMs(200L);
        HttpResponse<String> issueResp = mockResponse(200, "{\"id\":\"iss-3\"}");
        HttpResponse<String> dispatchResp = mockResponse(200, "{\"runId\":\"run-3\"}");
        HttpResponse<String> runningResp = mockResponse(200, "{\"id\":\"run-3\",\"status\":\"running\"}");

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(issueResp, dispatchResp, runningResp);

        RecordingSink sink = new RecordingSink();
        AgentExecutor.ExecOutcome outcome = executor.start(sampleRequest("ai/CT-3"), sink)
                .await(Duration.ofSeconds(5));

        assertThat(outcome).isEqualTo(AgentExecutor.ExecOutcome.UNKNOWN);
        assertThat(sink.finishSummary.get()).contains("超时");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("取消时调用 DELETE /api/runs/{runId}")
    void cancelCallsDeleteRun() throws Exception {
        HttpResponse<String> okResp = mockResponse(200, "{}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(okResp);

        client.cancelRun("run-99");
        verify(httpClient).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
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
