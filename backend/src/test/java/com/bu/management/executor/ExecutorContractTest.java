package com.bu.management.executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bu.management.service.AiModelConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 执行器插槽的契约：同一条请求换执行器，编排层看到的事件与终态一致。
 *
 * <p>这条测试就是「切换执行器不改业务代码」的可执行证明：两个实现收到同一个
 * {@link AgentExecutor.ExecRequest}，产出同样形状的 sink 事件。
 */
class ExecutorContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("cli 与 sidecar 对同一请求给出同形状事件与终态")
    void bothExecutorsExposeSameContract() throws Exception {
        HttpServer server = sseServer();
        try {
            CommandExecutor cli = new CommandExecutor();
            ReflectionTestUtils.setField(cli, "timeoutSeconds", 10L);
            SidecarExecutor sidecar = new SidecarExecutor(objectMapper);
            ReflectionTestUtils.setField(sidecar, "baseUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            ReflectionTestUtils.setField(sidecar, "token", "");
            ReflectionTestUtils.setField(sidecar, "defaultProvider", "deepseek");
            ReflectionTestUtils.setField(sidecar, "defaultModel", "deepseek-chat");
            ReflectionTestUtils.setField(sidecar, "timeoutSeconds", 10L);

            ExecutorRegistry registry = new ExecutorRegistry(List.of(cli, sidecar));
            assertThat(registry.supports("cli")).isTrue();
            assertThat(registry.supports("sidecar")).isTrue();

            AgentExecutor.ExecRequest cliReq = request(List.of("/bin/sh", "-c", "echo 结论一"));
            AgentExecutor.ExecRequest sidecarReq = request(null);

            Recorder cliSink = new Recorder();
            Recorder sidecarSink = new Recorder();

            AgentExecutor.ExecOutcome cliOutcome = registry.require("cli")
                    .start(cliReq, cliSink).await(Duration.ofSeconds(10));
            AgentExecutor.ExecOutcome sidecarOutcome = registry.require("sidecar")
                    .start(sidecarReq, sidecarSink).await(Duration.ofSeconds(10));

            assertThat(cliOutcome).isEqualTo(AgentExecutor.ExecOutcome.OK);
            assertThat(sidecarOutcome).isEqualTo(AgentExecutor.ExecOutcome.OK);
            assertThat(cliSink.texts).anySatisfy(t -> assertThat(t).contains("结论一"));
            assertThat(sidecarSink.texts).anySatisfy(t -> assertThat(t).contains("结论二"));
            // 两边都只报一次终态，编排层不需要知道执行器是谁
            assertThat(cliSink.finished.get()).isEqualTo(AgentExecutor.ExecOutcome.OK);
            assertThat(sidecarSink.finished.get()).isEqualTo(AgentExecutor.ExecOutcome.OK);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("未注册的执行器：明确报错，不退化成默认执行器")
    void unknownExecutorIsAnError() {
        ExecutorRegistry registry = new ExecutorRegistry(List.of(new CommandExecutor()));
        assertThat(registry.supports("dsh-acp")).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> registry.require("dsh-acp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未注册的执行器");
    }

    @Test
    @DisplayName("sidecar 自动补齐默认模型凭据（glm→zhipu）并携带 X-Sidecar-Token")
    void sidecarResolvesDefaultModelAndSendsToken() throws Exception {
        AtomicReference<String> seenToken = new AtomicReference<>();
        AtomicReference<String> seenBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/runs", exchange -> {
            seenToken.set(exchange.getRequestHeaders().getFirst("X-Sidecar-Token"));
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String resp = "event: message_delta\n"
                    + "data: {\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n"
                    + "event: run_end\n"
                    + "data: {}\n\n";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            AiModelConfigService modelService = mock(AiModelConfigService.class);
            when(modelService.defaultModel()).thenReturn(Optional.of(
                    new AiModelConfigService.ModelOption("glm", "glm-5", "GLM-5")));
            when(modelService.resolveModelConfig("glm", "glm-5")).thenReturn(
                    new AiModelConfigService.ModelConfig(
                            "https://open.bigmodel.cn/api/paas/v4", "glm-5", "sk-demo", "http://mihomo:7890"));

            SidecarExecutor sidecar = new SidecarExecutor(objectMapper);
            ReflectionTestUtils.setField(sidecar, "baseUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            ReflectionTestUtils.setField(sidecar, "token", "sec-tok");
            ReflectionTestUtils.setField(sidecar, "defaultProvider", "deepseek");
            ReflectionTestUtils.setField(sidecar, "defaultModel", "deepseek-chat");
            ReflectionTestUtils.setField(sidecar, "timeoutSeconds", 10L);
            ReflectionTestUtils.setField(sidecar, "aiModelConfigService", modelService);

            Recorder sink = new Recorder();
            AgentExecutor.ExecOutcome out = sidecar.start(request(null), sink).await(Duration.ofSeconds(10));
            assertThat(out).isEqualTo(AgentExecutor.ExecOutcome.OK);
            assertThat(seenToken.get()).isEqualTo("sec-tok");
            JsonNode reqJson = objectMapper.readTree(seenBody.get());
            assertThat(reqJson.path("provider").asText()).isEqualTo("zhipu");
            assertThat(reqJson.path("model").asText()).isEqualTo("glm-5");
            assertThat(reqJson.path("baseUrl").asText()).isEqualTo("https://open.bigmodel.cn/api/paas/v4");
            assertThat(reqJson.path("apiKey").asText()).isEqualTo("sk-demo");
            assertThat(reqJson.path("proxy").asText()).isEqualTo("http://mihomo:7890");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("sidecar 无默认模型时回退到 listAvailableModels() 的首个可用模型")
    void sidecarFallsBackToAvailableModelsWhenDefaultMissing() throws Exception {
        AtomicReference<String> seenToken = new AtomicReference<>();
        AtomicReference<String> seenBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/runs", exchange -> {
            seenToken.set(exchange.getRequestHeaders().getFirst("X-Sidecar-Token"));
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String resp = "event: message_delta\n"
                    + "data: {\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n"
                    + "event: run_end\n"
                    + "data: {}\n\n";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            AiModelConfigService modelService = mock(AiModelConfigService.class);
            when(modelService.defaultModel()).thenReturn(Optional.empty());
            when(modelService.listAvailableModels()).thenReturn(List.of(
                    new AiModelConfigService.ModelOption("deepseek", "deepseek-chat", "DeepSeek")));
            when(modelService.resolveModelConfig("deepseek", "deepseek-chat")).thenReturn(
                    new AiModelConfigService.ModelConfig(
                            "https://api.deepseek.com/v1", "deepseek-chat", "sk-fallback", null));

            SidecarExecutor sidecar = new SidecarExecutor(objectMapper);
            ReflectionTestUtils.setField(sidecar, "baseUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            ReflectionTestUtils.setField(sidecar, "token", "sec-tok");
            ReflectionTestUtils.setField(sidecar, "defaultProvider", "deepseek");
            ReflectionTestUtils.setField(sidecar, "defaultModel", "deepseek-chat");
            ReflectionTestUtils.setField(sidecar, "timeoutSeconds", 10L);
            ReflectionTestUtils.setField(sidecar, "aiModelConfigService", modelService);

            Recorder sink = new Recorder();
            AgentExecutor.ExecOutcome out = sidecar.start(request(null), sink).await(Duration.ofSeconds(10));
            assertThat(out).isEqualTo(AgentExecutor.ExecOutcome.OK);
            assertThat(seenToken.get()).isEqualTo("sec-tok");
            JsonNode reqJson = objectMapper.readTree(seenBody.get());
            assertThat(reqJson.path("provider").asText()).isEqualTo("deepseek");
            assertThat(reqJson.path("model").asText()).isEqualTo("deepseek-chat");
            assertThat(reqJson.path("baseUrl").asText()).isEqualTo("https://api.deepseek.com/v1");
            assertThat(reqJson.path("apiKey").asText()).isEqualTo("sk-fallback");
            assertThat(reqJson.has("proxy")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    private AgentExecutor.ExecRequest request(List<String> command) {
        return new AgentExecutor.ExecRequest("run-1", "node-1", 0, 7L, 1L,
                "你是夜间助手", "写一条结论", null, command, Map.of());
    }

    /** 假 sidecar：吐两条 SSE 事件就关流。 */
    private HttpServer sseServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/runs", exchange -> {
            String body = "event: message_delta\n"
                    + "data: {\"delta\":{\"type\":\"text_delta\",\"text\":\"结论二\"}}\n\n"
                    + "event: run_end\n"
                    + "data: {}\n\n";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    /** 收集 sink 事件，便于跨执行器比较。 */
    private static final class Recorder implements AgentExecutor.ExecSink {
        final List<String> texts = new ArrayList<>();
        final AtomicReference<AgentExecutor.ExecOutcome> finished = new AtomicReference<>();

        @Override
        public void onSession(String executorSessionId) {
        }

        @Override
        public void onText(String delta) {
            texts.add(delta);
        }

        @Override
        public void onThinking(String delta) {
        }

        @Override
        public void onToolCall(String callId, String toolName, String argsJson) {
        }

        @Override
        public void onToolResult(String callId, String resultJson, boolean isError) {
        }

        @Override
        public void onFinish(AgentExecutor.ExecOutcome outcome, String summary) {
            finished.compareAndSet(null, outcome);
        }
    }
}
