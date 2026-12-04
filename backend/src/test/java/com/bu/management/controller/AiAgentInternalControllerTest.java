package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bu.management.config.AiAgentProperties;
import com.bu.management.service.AiAgentToolService;
import com.bu.management.vo.AiAgentToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/** Sidecar 内部路由：真实 toolCallId 必须原样进入 service。 */
class AiAgentInternalControllerTest {

    @Test
    @DisplayName("工具回调把 toolCallId 透传给 service，不改为随机 ID")
    void passesToolCallIdToService() {
        AiAgentToolService service = mock(AiAgentToolService.class);
        AiAgentProperties properties = new AiAgentProperties();
        ObjectMapper mapper = new ObjectMapper();
        AiAgentInternalController controller =
                new AiAgentInternalController(service, properties, mapper);
        when(service.execute("run-1", "save_artifact", "{\"projectId\":9}",
                "tc-real-1")).thenReturn(new AiAgentToolResult("ok", false));

        ResponseEntity<?> response = controller.execute(mapper.createObjectNode()
                .put("runId", "run-1")
                .put("toolName", "save_artifact")
                .put("toolCallId", "tc-real-1")
                .set("args", mapper.createObjectNode().put("projectId", 9)),
                new MockHttpServletRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(service).execute("run-1", "save_artifact", "{\"projectId\":9}", "tc-real-1");
    }
    @Test
    @DisplayName("显式非文本 ID 拒绝，不能按旧协议缺字段处理")
    void rejectsExplicitNonTextId() {
        AiAgentToolService service = mock(AiAgentToolService.class);
        ObjectMapper mapper = new ObjectMapper();
        AiAgentInternalController controller =
                new AiAgentInternalController(service, new AiAgentProperties(), mapper);
        var body = mapper.createObjectNode().put("runId", "run-1").put("toolName", "save_artifact");

        assertThat(controller.execute(body.put("toolCallId", 17), new MockHttpServletRequest())
                .getBody()).isEqualTo(new AiAgentToolResult("工具调用 ID 必须为文本", true));
        assertThat(controller.execute(body.putNull("toolCallId"), new MockHttpServletRequest())
                .getBody()).isEqualTo(new AiAgentToolResult("工具调用 ID 必须为文本", true));
        verifyNoInteractions(service);
    }

}
