package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bu.management.dto.CreateDesignWorkLogDTO;
import com.bu.management.entity.DesignWorkLog;
import com.bu.management.service.DesignWorkLogService.PlanChange;
import com.bu.management.service.DesignWorkLogService.PlanConflict;
import com.bu.management.service.DesignWorkLogService.PlanUpdate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:design_plan_tx;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=USER")
@ActiveProfiles("test")
class DesignPlanDbTest {

    private static final Long REQUIREMENT = 19L;
    private static final Long ORIGINAL_ACTOR = 8L;
    private static final Long EDITOR = 9L;
    private static final LocalDateTime PLAN_TIME = LocalDateTime.of(2026, 12, 12, 13, 0);

    @Autowired private DesignWorkLogService service;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void initialize() {
        dropTables();
        jdbc.execute("""
                CREATE TABLE requirement (
                    id BIGINT PRIMARY KEY,
                    req_no VARCHAR(50), title VARCHAR(200), description CLOB,
                    type VARCHAR(20), business_line_id BIGINT, project_id BIGINT,
                    customer_contact_id BIGINT, status VARCHAR(20), priority VARCHAR(20),
                    source VARCHAR(20), expected_online_date DATE, estimated_online_date DATE,
                    actual_online_date DATE, creator_id BIGINT, created_at TIMESTAMP,
                    updated_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE design_work_log (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    requirement_id BIGINT NOT NULL, work_type VARCHAR(20) NOT NULL,
                    designer_id BIGINT NOT NULL, estimated_hours DECIMAL(10,2), actual_hours DECIMAL(10,2),
                    result_url VARCHAR(500), work_content CLOB, planned_completed_at TIMESTAMP,
                    status VARCHAR(20), started_at TIMESTAMP, completed_at TIMESTAMP,
                    created_at TIMESTAMP, updated_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE requirement_design (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY, requirement_id BIGINT NOT NULL,
                    prototype_status VARCHAR(20), ui_status VARCHAR(20), tech_solution_status VARCHAR(20),
                    all_completed_at TIMESTAMP, created_at TIMESTAMP, updated_at TIMESTAMP
                )
                """);
        jdbc.update("INSERT INTO requirement(id,status) VALUES(?,?)", REQUIREMENT, "待设计");
    }

    @AfterEach
    void dropTables() {
        jdbc.execute("DROP TABLE IF EXISTS requirement_design");
        jdbc.execute("DROP TABLE IF EXISTS design_work_log");
        jdbc.execute("DROP TABLE IF EXISTS requirement");
    }

    @Test
    void stalePlanCannotRemoveAnUpdatedEntryAndPlanningDoesNotChangeItsAuditActor() {
        service.createWorkLog(newWorkLog("原型设计"), ORIGINAL_ACTOR);
        var original = service.readPlan(REQUIREMENT);
        var saved = service.savePlan(REQUIREMENT, new PlanUpdate(original.version(), List.of(
                new PlanChange("原型设计", true, BigDecimal.TEN, PLAN_TIME),
                new PlanChange("UI设计", true, BigDecimal.valueOf(7), PLAN_TIME))), EDITOR);

        assertThat(saved.entries()).extracting(DesignWorkLog::getDesignerId)
                .containsExactly(ORIGINAL_ACTOR, EDITOR);
        assertThat(saved.entries()).extracting(DesignWorkLog::getEstimatedHours)
                .containsExactly(new BigDecimal("10.00"), new BigDecimal("7.00"));
        assertThatThrownBy(() -> service.savePlan(REQUIREMENT, new PlanUpdate(original.version(), List.of(
                new PlanChange("原型设计", false, null, null))), ORIGINAL_ACTOR))
                .isInstanceOf(PlanConflict.class);
        assertThat(service.readPlan(REQUIREMENT).version()).isEqualTo(saved.version());
    }

    @Test
    void planCreateDoesNotUpsertAStageAddedSinceItsSnapshot() {
        var empty = service.readPlan(REQUIREMENT);
        service.createWorkLog(newWorkLog("UI设计"), ORIGINAL_ACTOR);

        assertThatThrownBy(() -> service.savePlan(REQUIREMENT, new PlanUpdate(empty.version(), List.of(
                new PlanChange("UI设计", true, BigDecimal.TEN, PLAN_TIME))), EDITOR))
                .isInstanceOf(PlanConflict.class);
        DesignWorkLog kept = service.readPlan(REQUIREMENT).entries().get(0);
        assertThat(kept.getDesignerId()).isEqualTo(ORIGINAL_ACTOR);
        assertThat(kept.getEstimatedHours()).isEqualByComparingTo("5");
    }

    @Test
    void failureDuringSecondDatabaseWriteRollsBackTheFirstChange() {
        service.createWorkLog(newWorkLog("原型设计"), ORIGINAL_ACTOR);
        var before = service.readPlan(REQUIREMENT);
        jdbc.execute("""
                ALTER TABLE design_work_log ADD CONSTRAINT synthetic_write_failure
                    CHECK (work_type <> 'UI设计' OR estimated_hours < 100)
                """);

        assertThatThrownBy(() -> service.savePlan(REQUIREMENT, new PlanUpdate(before.version(), List.of(
                new PlanChange("原型设计", true, BigDecimal.TEN, PLAN_TIME),
                new PlanChange("UI设计", true, new BigDecimal("150.00"), PLAN_TIME))), EDITOR))
                .isInstanceOf(RuntimeException.class);

        var after = service.readPlan(REQUIREMENT);
        assertThat(after.version()).isEqualTo(before.version());
        assertThat(after.entries()).hasSize(1);
        assertThat(after.entries().get(0).getEstimatedHours()).isEqualByComparingTo("5");
    }

    private CreateDesignWorkLogDTO newWorkLog(String workType) {
        CreateDesignWorkLogDTO dto = new CreateDesignWorkLogDTO();
        dto.setRequirementId(REQUIREMENT);
        dto.setWorkType(workType);
        dto.setEstimatedHours(BigDecimal.valueOf(5));
        dto.setPlannedCompletedAt(PLAN_TIME);
        return dto;
    }
}
