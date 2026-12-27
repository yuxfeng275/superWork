package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 巡检汇入的真实 SQL 窗口：项目归属收窄、实际发生时刻上界先于排序/LIMIT。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:fact_window_ingest;MODE=MySQL;DB_CLOSE_DELAY=-1;"
                + "DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=30000;NON_KEYWORDS=USER"
})
@ActiveProfiles("test")
class ProjectFactWindowIngestDbTest {

    private static final long PROJECT = 11L;
    private static final long OTHER_PROJECT = 12L;

    @Autowired private ProjectFactService factService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        dropTables();
        jdbc.execute("""
                CREATE TABLE project_fact (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    project_id BIGINT NOT NULL,
                    source_type VARCHAR(32) NOT NULL,
                    source_ref VARCHAR(255) NOT NULL,
                    actor_id BIGINT,
                    happened_at TIMESTAMP NOT NULL,
                    title VARCHAR(300),
                    body TEXT,
                    digest VARCHAR(1000),
                    visibility VARCHAR(16) NOT NULL,
                    dedupe_hash CHAR(64) NOT NULL UNIQUE,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE meeting (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    owner_user_id BIGINT,
                    title VARCHAR(300),
                    meeting_date DATE,
                    project_id BIGINT,
                    duration_seconds INT,
                    audio_file_path VARCHAR(500),
                    audio_size_bytes BIGINT,
                    audio_sha256 VARCHAR(64),
                    status VARCHAR(32),
                    transcript_json TEXT,
                    corrected_transcript_json TEXT,
                    summary_json TEXT,
                    generation_model VARCHAR(100),
                    generation_error TEXT,
                    confirmed_by BIGINT,
                    confirmed_at TIMESTAMP,
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE email_message (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    owner_user_id BIGINT,
                    project_id BIGINT,
                    account_id BIGINT,
                    folder VARCHAR(128),
                    uid_validity BIGINT,
                    uid BIGINT,
                    internet_message_id VARCHAR(998),
                    subject VARCHAR(1000),
                    sender_name VARCHAR(500),
                    sender_address VARCHAR(320),
                    to_addresses_json VARCHAR(2000),
                    cc_addresses_json VARCHAR(2000),
                    received_at TIMESTAMP,
                    body_preview VARCHAR(1000),
                    body_text TEXT,
                    attachments_json VARCHAR(2000),
                    ai_interpretation_status VARCHAR(32),
                    ai_interpretation_json TEXT,
                    ai_interpretation_model VARCHAR(100),
                    ai_interpretation_error TEXT,
                    ai_interpreted_at TIMESTAMP,
                    grouping_status VARCHAR(32),
                    grouping_method VARCHAR(32),
                    grouping_confidence DECIMAL(5,4),
                    grouping_reason TEXT,
                    grouping_model VARCHAR(100),
                    grouping_alias VARCHAR(100),
                    grouped_at TIMESTAMP,
                    created_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE yunxiao_workitem_cache (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    yunxiao_workitem_id VARCHAR(100),
                    yunxiao_project_id VARCHAR(100),
                    project_id BIGINT,
                    serial_number VARCHAR(100),
                    category VARCHAR(20),
                    title VARCHAR(500),
                    status VARCHAR(100),
                    normalized_status VARCHAR(50),
                    yunxiao_assignee_id VARCHAR(100),
                    assignee_name VARCHAR(100),
                    estimated_hours DECIMAL(10,2),
                    actual_hours DECIMAL(10,2),
                    raw_json TEXT,
                    source_created_at TIMESTAMP,
                    source_updated_at TIMESTAMP,
                    due_date DATE,
                    active INT,
                    last_synced_at TIMESTAMP,
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE bu_key_matter (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    project_id BIGINT,
                    owner_id BIGINT,
                    title VARCHAR(300),
                    description TEXT,
                    priority VARCHAR(2),
                    status VARCHAR(20),
                    progress INT,
                    start_date DATE,
                    planned_completion_date DATE,
                    completed_at TIMESTAMP,
                    sort_order INT,
                    created_by BIGINT,
                    updated_at TIMESTAMP,
                    created_at TIMESTAMP,
                    deleted_at TIMESTAMP,
                    deleted_by BIGINT,
                    delete_reason VARCHAR(500)
                )
                """);
    }

    @AfterEach
    void tearDown() {
        dropTables();
    }

    @Test
    @DisplayName("巡检只处理当前项目窗口，不碰未归属/他项目，且 200 条窗口后数据不挤掉窗口内邮件")
    void strictWindowKeepsProjectAndDateBoundaries() {
        LocalDateTime since = LocalDateTime.of(2026, 12, 2, 0, 0);
        LocalDateTime until = LocalDateTime.of(2026, 12, 5, 0, 0);

        // 窗口内合法邮件；另一个项目同窗口邮件不应被汇入。
        insertEmail(501L, PROJECT, LocalDateTime.of(2026, 12, 4, 10, 0));
        insertEmail(502L, PROJECT, null, LocalDateTime.of(2026, 12, 4, 12, 0));
        insertEmail(601L, OTHER_PROJECT, LocalDateTime.of(2026, 12, 4, 11, 0));
        // 窗口之后 201 条，占满普通默认 LIMIT；上界必须先于排序/LIMIT 生效。
        for (int i = 0; i < 201; i++) {
            insertEmail(1000L + i, PROJECT,
                    LocalDateTime.of(2026, 12, 6, 0, 0).plusSeconds(i));
        }

        // 未归属会议不能被巡检读取或推断归属；当前项目和窗口内会议应正常入库。
        insertMeeting(701L, null, LocalDate.of(2026, 12, 4));
        insertMeeting(702L, PROJECT, LocalDate.of(2026, 12, 4));
        insertMeeting(703L, PROJECT, LocalDate.of(2026, 12, 6));
        // 窗口内召开、但创建/更新很早的会议必须靠实际 meetingDate 进入。
        insertMeeting(704L, PROJECT, LocalDate.of(2026, 12, 4),
                LocalDateTime.of(2026, 11, 1, 9, 0), LocalDateTime.of(2026, 11, 1, 9, 0));
        // 很早召开、后来更新越过下界的会议不能进入。
        insertMeeting(705L, PROJECT, LocalDate.of(2026, 11, 20),
                LocalDateTime.of(2026, 12, 4, 9, 0), LocalDateTime.of(2026, 12, 4, 9, 0));

        int changed = factService.ingestProjectWindow(PROJECT, since, until);

        assertThat(changed).isEqualTo(4);
        assertThat(factCount("EMAIL", "email_message:501")).isEqualTo(1);
        assertThat(factCount("EMAIL", "email_message:502")).isEqualTo(1);
        assertThat(factCount("EMAIL", "email_message:601")).isZero();
        assertThat(factCount("EMAIL", "email_message:1000")).isZero();
        assertThat(factCount("MEETING", "meeting:702")).isEqualTo(1);
        assertThat(factCount("MEETING", "meeting:704")).isEqualTo(1);
        assertThat(factCount("MEETING", "meeting:703")).isZero();
        assertThat(factCount("MEETING", "meeting:705")).isZero();
        assertThat(factCount("MEETING", "meeting:701")).isZero();
        assertThat(jdbc.queryForObject("SELECT project_id FROM meeting WHERE id=701", Long.class))
                .isNull();
    }

    private void insertEmail(long id, long projectId, LocalDateTime receivedAt) {
        insertEmail(id, projectId, receivedAt, receivedAt);
    }

    private void insertEmail(long id, long projectId, LocalDateTime receivedAt,
                             LocalDateTime createdAt) {
        jdbc.update("""
                INSERT INTO email_message
                    (id, owner_user_id, project_id, subject, sender_address, received_at,
                     body_text, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, 7L, projectId, "mail-" + id, "sender@example.com",
                receivedAt == null ? null : Timestamp.valueOf(receivedAt),
                "正文-" + id, Timestamp.valueOf(createdAt));
    }

    private void insertMeeting(long id, Long projectId, LocalDate meetingDate) {
        insertMeeting(id, projectId, meetingDate, meetingDate.atStartOfDay(),
                meetingDate.atStartOfDay());
    }

    private void insertMeeting(long id, Long projectId, LocalDate meetingDate,
                               LocalDateTime createdAt, LocalDateTime updatedAt) {
        jdbc.update("""
                INSERT INTO meeting
                    (id, owner_user_id, title, meeting_date, project_id, summary_json,
                     created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, 7L, "meeting-" + id, java.sql.Date.valueOf(meetingDate), projectId,
                "{\"summary\":\"synthetic\"}", Timestamp.valueOf(createdAt),
                Timestamp.valueOf(updatedAt));
    }

    private long factCount(String sourceType, String sourceRef) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM project_fact WHERE source_type=? AND source_ref=?
                """, Long.class, sourceType, sourceRef);
        return count == null ? 0 : count;
    }

    private void dropTables() {
        for (String table : new String[]{"project_fact", "meeting", "email_message",
                "yunxiao_workitem_cache", "bu_key_matter"}) {
            jdbc.execute("DROP TABLE IF EXISTS " + table);
        }
    }
}
