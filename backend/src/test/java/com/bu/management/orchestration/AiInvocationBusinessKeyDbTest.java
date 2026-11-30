package com.bu.management.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.bu.management.entity.AiInvocation;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 真实 H2 / MyBatis：稳定业务键、旧行对账、UNKNOWN 不回放和大小写边界。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_invocation_key;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class AiInvocationBusinessKeyDbTest {

    private static final Long RUN = 5L;
    private static final Long NODE = 11L;
    private static final Long USER = 7L;
    private static final Long PROJECT = 9L;

    @Autowired private AiInvocationService service;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.execute("DROP TABLE IF EXISTS ai_invocation");
        jdbc.execute("""
                CREATE TABLE ai_invocation (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    node_id BIGINT NOT NULL,
                    attempt INT NOT NULL,
                    call_id VARCHAR_IGNORECASE(64) NOT NULL,
                    logical_action_key VARCHAR(120) NOT NULL,
                    tool_name VARCHAR(64) NOT NULL,
                    args_json CLOB NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    result_json CLOB NULL,
                    error_code VARCHAR(64) NULL,
                    started_at TIMESTAMP NOT NULL,
                    finished_at TIMESTAMP NULL,
                    replayed_from BIGINT NULL,
                    approval_json CLOB NULL,
                    CONSTRAINT uk_inv_call UNIQUE (run_id, node_id, attempt, call_id),
                    CONSTRAINT uk_inv_action UNIQUE (run_id, logical_action_key)
                )
                """);
    }

    @AfterEach
    void tearDown() {
        jdbc.execute("DROP TABLE IF EXISTS ai_invocation");
    }

    @Test
    @DisplayName("同一业务意图换 callId/attempt 只保留一行；不同节点/对象/批准版本能区分")
    void stableIntentIgnoresCallIdAndAttemptButKeepsBusinessBoundary() {
        AiInvocationService.BeginCall first = callWithIntent("tc-1", 1, "intent-a", "none", NODE);
        AiInvocationService.BeginResult a = service.begin(first);
        assertThat(a.replayable()).isFalse();
        assertThat(a.inFlight()).isFalse();
        service.succeed(a.invocation().getId(), "{\"content\":\"ok\",\"isError\":false}");

        AiInvocationService.BeginResult sameRetry = service.begin(
                callWithIntent("tc-2", 2, "intent-a", "none", NODE));
        assertThat(sameRetry.replayable()).isTrue();
        assertThat(count()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT call_id FROM ai_invocation", String.class))
                .isEqualTo("tc-1");

        AiInvocationService.BeginResult otherNode = service.begin(
                callWithIntent("tc-3", 1, "intent-a", "none", 12L));
        assertThat(otherNode.replayable()).isFalse();
        assertThat(otherNode.inFlight()).isFalse();
        assertThat(count()).isEqualTo(2);

        AiInvocationService.BeginResult otherObject = service.begin(
                callWithIntent("tc-4", 1, "intent-b", "none", NODE));
        assertThat(otherObject.replayable()).isFalse();
        assertThat(count()).isEqualTo(3);

        AiInvocationService.BeginResult approved = service.begin(
                callWithIntent("tc-5", 2, "intent-a", "approved:gate-1", NODE));
        assertThat(approved.replayable()).isFalse();
        assertThat(count()).isEqualTo(4);
    }

    @Test
    @DisplayName("同 node/attempt 的大小写不同真实 callId：不误回放，也不写入第二行")
    void caseVariantCallIdIsNotTreatedAsSameReceipt() {
        AiInvocationService.BeginResult first = service.begin(
                callWithIntent("Call-A", 1, "intent-a", "none", NODE));
        service.succeed(first.invocation().getId(), "{\"content\":\"ok\",\"isError\":false}");

        AiInvocationService.BeginResult caseVariantDifferentIntent = service.begin(
                callWithIntent("call-a", 1, "intent-b", "none", NODE));

        assertThat(caseVariantDifferentIntent.blocked()).isTrue();
        assertThat(caseVariantDifferentIntent.replayable()).isFalse();
        assertThat(count()).isEqualTo(1);
    }

    @Test
    @DisplayName("历史旧算法行：SUCCEEDED 可回放，UNKNOWN 必须待核对，不生成新行")
    void legacyRowsAreReconciledWithoutReplayOfUnknown() {
        insertLegacy("legacy-ok", 2, "同一动作", "SUCCEEDED",
                "{\"content\":\"old-ok\",\"isError\":false}");
        AiInvocationService.BeginResult ok = service.begin(
                call("new-ok", 3, "none", NODE));
        assertThat(ok.replayable()).isTrue();
        assertThat(ok.blocked()).isFalse();
        assertThat(count()).isEqualTo(1);

        insertLegacy("legacy-blank-success", 6, "空白成功", "SUCCEEDED", null, 13L);
        AiInvocationService.BeginResult blank = service.begin(
                call("new-blank", 7, "none", 13L, "空白成功"));
        assertThat(blank.blocked()).isTrue();
        assertThat(blank.replayable()).isFalse();
        assertThat(count()).isEqualTo(2);

        insertLegacy("legacy-unknown", 4, "未知动作", "UNKNOWN", null, 14L);
        AiInvocationService.BeginResult unknown = service.begin(
                call("new-unknown", 5, "none", 14L, "未知动作"));
        assertThat(unknown.blocked()).isTrue();
        assertThat(unknown.replayable()).isFalse();
        assertThat(count()).isEqualTo(3);
    }

    @Test
    @DisplayName("旧晨报缺日期：用服务端核准日兜底；显式错日/同槽 UNKNOWN 不被成功遮蔽")
    void legacyBriefMissingDateUsesApprovedDateAndConflictsAreClosed() {
        String noDate = "{\"projectId\":9,\"content\":\"旧无日期晨报\"}";
        String oldKey = service.logicalActionKey("save_daily_brief", noDate, 2);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, NODE, 2, "legacy-no-date", oldKey, "save_daily_brief", noDate,
                "UNKNOWN", null, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));

        AiInvocationService.BeginResult blocked = service.begin(briefCall(
                "new-no-date", 3, "2026-12-05", "新正文"));
        assertThat(blocked.blocked()).isTrue();
        assertThat(count()).isEqualTo(1);

        // 同槽再放一条更晚的成功旧行；UNKNOWN 仍必须优先，不能被成功遮蔽。
        String successKey = service.logicalActionKey("save_daily_brief", noDate, 1);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, NODE, 1, "legacy-no-date-success", successKey,
                "save_daily_brief", noDate, "SUCCEEDED",
                "{\"content\":\"old success\",\"isError\":false}",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(1)));
        AiInvocationService.BeginResult unknownWins = service.begin(briefCall(
                "new-no-date-2", 6, "2026-12-05", "新正文"));
        assertThat(unknownWins.blocked()).isTrue();
        assertThat(count()).isEqualTo(2);

        String wrongDate = "{\"projectId\":9,\"briefDate\":\"2026-12-04\","
                + "\"content\":\"旧错日晨报\"}";
        String wrongKey = service.logicalActionKey("save_daily_brief", wrongDate, 4);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, 13L, NODE, 4, "legacy-wrong-date", wrongKey, "save_daily_brief", wrongDate,
                "SUCCEEDED", "{\"content\":\"fake\",\"isError\":false}",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
        // 用另一个 run 的同节点场景，确认错日不能重写；这里直接复用 begin 的 run 会被别的行干扰，
        // 因此以独立 run 验证 conflict 的闭锁语义。
        AiInvocationService.BeginCall wrongCall = new AiInvocationService.BeginCall(
                13L, NODE, 5, "new-wrong-date", "save_daily_brief",
                "{\"projectId\":9,\"briefDate\":\"2026-12-05\",\"content\":\"新正文\"}",
                USER, PROJECT, service.businessSlot("save_daily_brief",
                        "{\"projectId\":9,\"briefDate\":\"2026-12-05\","
                                + "\"content\":\"新正文\"}", PROJECT,
                        java.time.LocalDate.of(2026, 12, 5)), "none");
        assertThat(service.begin(wrongCall).blocked()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_invocation WHERE run_id=13",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("旧晨报缺日期但 SUCCEEDED：按服务端核准日复用旧回执")
    void legacyBriefMissingDateSuccessReplays() {
        String noDate = "{\"projectId\":9,\"content\":\"旧成功无日期\"}";
        String oldKey = service.logicalActionKey("save_daily_brief", noDate, 2);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, 15L, NODE, 2, "legacy-no-date-success-only", oldKey,
                "save_daily_brief", noDate, "SUCCEEDED",
                "{\"content\":\"晨报已保存（id=1，日期 2026-12-05）\",\"isError\":false}",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
        AiInvocationService.BeginCall retry = new AiInvocationService.BeginCall(
                15L, NODE, 3, "new-no-date-success-only", "save_daily_brief",
                "{\"projectId\":9,\"content\":\"新正文\"}", USER, PROJECT,
                service.businessSlot("save_daily_brief", "{\"projectId\":9,"
                        + "\"content\":\"新正文\"}", PROJECT,
                        java.time.LocalDate.of(2026, 12, 5)), "none");

        AiInvocationService.BeginResult result = service.begin(retry);

        assertThat(result.replayable()).isTrue();
        assertThat(result.blocked()).isFalse();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_invocation WHERE run_id=15", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("旧晨报行按业务槽位对账：正文/JSON 排版变化、旧 UNKNOWN 仍命中")
    void legacyBriefSlotIgnoresChangedBody() {
        String oldArgs = "{\n \"briefDate\": \"2026-12-05\", \"content\": \"旧晨报\", "
                + "\"projectId\": 9 }";
        String oldKey = service.logicalActionKey("save_daily_brief", oldArgs, 2);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, NODE, 2, "legacy-brief", oldKey, "save_daily_brief", oldArgs,
                "UNKNOWN", null, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
        AiInvocationService.BeginCall retry = new AiInvocationService.BeginCall(
                RUN, NODE, 3, "new-brief", "save_daily_brief",
                "{\"briefDate\":\"2026-12-05\",\"content\":\"新晨报\",\"projectId\":9}",
                USER, PROJECT, service.businessSlot("save_daily_brief",
                        "{\"briefDate\":\"2026-12-05\",\"content\":\"新晨报\","
                                + "\"projectId\":9}", PROJECT, java.time.LocalDate.of(2026, 12, 5)),
                "none");

        AiInvocationService.BeginResult result = service.begin(retry);

        assertThat(result.blocked()).isTrue();
        assertThat(count()).isEqualTo(1);
    }

    @Test
    @DisplayName("同一 callId 用于不同工具/作用域：不得回放别的收据")
    void sameCallIdDifferentToolDoesNotReplayAnotherReceipt() {
        AiInvocationService.BeginResult artifact = service.begin(
                call("same-id", 1, "none", NODE));
        service.succeed(artifact.invocation().getId(), "{\"content\":\"artifact\",\"isError\":false}");
        String briefArgs = "{\"projectId\":9,\"briefDate\":\"2026-12-05\","
                + "\"content\":\"brief\"}";
        AiInvocationService.BeginCall briefCall = new AiInvocationService.BeginCall(
                RUN, NODE, 1, "brief-id", "save_daily_brief", briefArgs,
                USER, PROJECT, service.businessSlot("save_daily_brief", briefArgs,
                        PROJECT, java.time.LocalDate.of(2026, 12, 5)), "none");
        AiInvocationService.BeginResult brief = service.begin(briefCall);
        service.succeed(brief.invocation().getId(),
                "{\"content\":\"brief\",\"isError\":false}");

        AiInvocationService.BeginResult switched = service.begin(new AiInvocationService.BeginCall(
                RUN, NODE, 1, "same-id", "save_daily_brief", briefArgs,
                USER, PROJECT, briefCall.businessIntent(), "none"));

        assertThat(switched.blocked()).isTrue();
        assertThat(switched.replayable()).isFalse();
        assertThat(count()).isEqualTo(2);
    }

    @Test
    @DisplayName("同意图并发：真实唯一键只保留一行，不产生第二个执行")
    void concurrentStableIntentHasOneRow() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<AiInvocationService.BeginResult> first = pool.submit(() -> {
                start.await();
                return service.begin(callWithIntent("tc-a", 1, "intent-a", "none", NODE));
            });
            Future<AiInvocationService.BeginResult> second = pool.submit(() -> {
                start.await();
                return service.begin(callWithIntent("tc-b", 1, "intent-a", "none", NODE));
            });
            start.countDown();
            List<AiInvocationService.BeginResult> results = List.of(
                    first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));

            assertThat(results.stream().filter(r -> !r.replayable() && !r.inFlight()
                    && !r.blocked()).count()).isEqualTo(1);
            assertThat(count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private AiInvocationService.BeginCall call(String callId, int attempt,
                                                String approval, Long nodeId) {
        return call(callId, attempt, approval, nodeId, "同一动作");
    }

    private AiInvocationService.BeginCall call(String callId, int attempt,
                                                String approval, Long nodeId, String title) {
        String args = "{\"title\":\"" + title + "\",\"kind\":\"PLAN\"}";
        return new AiInvocationService.BeginCall(RUN, nodeId, attempt, callId,
                "save_artifact", args, USER, PROJECT,
                service.businessSlot("save_artifact", args, PROJECT, null), approval);
    }

    private AiInvocationService.BeginCall callWithIntent(String callId, int attempt, String intent,
                                                          String approval, Long nodeId) {
        return new AiInvocationService.BeginCall(RUN, nodeId, attempt, callId,
                "save_artifact", "{\"title\":\"同一动作\",\"kind\":\"PLAN\"}",
                USER, PROJECT, intent, approval);
    }

    private void insertLegacy(String callId, int attempt, String title, String status,
                              String resultJson) {
        insertLegacy(callId, attempt, title, status, resultJson, NODE);
    }

    private void insertLegacy(String callId, int attempt, String title, String status,
                              String resultJson, Long nodeId) {
        String args = "{\n  \"projectId\": 9, \"kind\": \"plan\", "
                + "\"content\": \"旧正文\", \"title\": \"" + title + "\", "
                + "\"evidence\": \"[1]\" }";
        String key = service.logicalActionKey("save_artifact", args, attempt);
        jdbc.update("""
                INSERT INTO ai_invocation(run_id,node_id,attempt,call_id,logical_action_key,
                    tool_name,args_json,status,result_json,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, RUN, nodeId, attempt, callId, key, "save_artifact", args, status,
                resultJson, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
    }

    private AiInvocationService.BeginCall briefCall(String callId, int attempt,
                                                     String date, String content) {
        String args = "{\"projectId\":9,\"briefDate\":\"" + date + "\","
                + "\"content\":\"" + content + "\"}";
        return new AiInvocationService.BeginCall(RUN, NODE, attempt, callId,
                "save_daily_brief", args, USER, PROJECT,
                service.businessSlot("save_daily_brief", args, PROJECT,
                        java.time.LocalDate.parse(date)), "none");
    }

    private int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_invocation", Integer.class);
    }
}
