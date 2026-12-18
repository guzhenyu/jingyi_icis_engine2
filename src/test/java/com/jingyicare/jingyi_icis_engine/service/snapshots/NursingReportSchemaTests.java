package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

class NursingReportSchemaTests extends TestsBase {
    @Test
    @Transactional
    void repeatableMigrationRetainsClinicalPayloadAndArchives() throws IOException {
        // 隔离旧版表结构，交由测试事务统一回滚。
        String ddl = new ClassPathResource(
            "config/db/migrations/2026-12-18-nursing-report-snapshots.sql")
            .getContentAsString(StandardCharsets.UTF_8)
            .replace("public.", "nursing_ddl_test.")
            .replace("BEGIN;", "").replace("COMMIT;", "");
        jdbc.execute("""
            CREATE SCHEMA nursing_ddl_test;
            CREATE TABLE nursing_ddl_test.patient_snapshots (payload TEXT);
            INSERT INTO nursing_ddl_test.patient_snapshots VALUES ('clinical');
            CREATE TABLE nursing_ddl_test.patient_nursing_reports (pid BIGINT);
            INSERT INTO nursing_ddl_test.patient_nursing_reports VALUES (1);
            CREATE TABLE nursing_ddl_test.patient_archives (document TEXT);
            INSERT INTO nursing_ddl_test.patient_archives VALUES ('archive');
            CREATE TABLE nursing_ddl_test.app_transaction_locks (resource_key TEXT);
            INSERT INTO nursing_ddl_test.app_transaction_locks VALUES
                ('patient_nursing_reports:1'), ('patient_snapshot:1'), ('patient_nursing_reports:x')
            """);
        jdbc.execute(ddl);
        jdbc.execute(ddl);
        assertThat(jdbc.queryForObject("""
            SELECT to_regclass('nursing_ddl_test.patient_nursing_reports') IS NULL
            """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("""
            SELECT payload FROM nursing_ddl_test.patient_snapshots
            """, String.class)).isEqualTo("clinical");
        assertThat(jdbc.queryForObject("""
            SELECT document FROM nursing_ddl_test.patient_archives
            """, String.class)).isEqualTo("archive");
        assertThat(jdbc.queryForList("""
            SELECT resource_key FROM nursing_ddl_test.app_transaction_locks
            """, String.class)).containsExactlyInAnyOrder(
                "patient_snapshot:1", "patient_nursing_reports:x");
    }

    @Autowired private JdbcTemplate jdbc;
}
