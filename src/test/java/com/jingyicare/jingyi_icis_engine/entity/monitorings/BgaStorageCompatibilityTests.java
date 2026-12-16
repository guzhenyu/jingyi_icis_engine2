package com.jingyicare.jingyi_icis_engine.entity.monitorings;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordJdbc;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

@Transactional
class BgaStorageCompatibilityTests extends TestsBase {
    @BeforeEach
    void createTemporaryTables() throws IOException {
        // 复用正式建表脚本的外键和活动记录部分唯一索引，所有 DDL 限在临时表内。
        jdbc.execute("CREATE TEMP TABLE patient_records (id BIGINT PRIMARY KEY)");
        jdbc.execute("SET LOCAL search_path TO pg_temp");
        jdbc.update("INSERT INTO patient_records VALUES (1), (2)");
        String schema = sql("schema.postgresql.sql");
        String ddl = schema.substring(schema.indexOf("CREATE TABLE patient_bga_records ("),
            schema.indexOf("CREATE TABLE patient_bga_record_details ("));
        jdbc.execute(ddl.replace("CREATE TABLE patient_bga_records",
            "CREATE TEMP TABLE patient_bga_records"));
    }

    @Test
    void freshSchemaAndJpaUseTheSameSourceDefault() throws IOException {
        assertThat(new PatientBgaRecord().getFromMonitoring()).isFalse();
        assertThat(PatientBgaRecord.builder().build().getFromMonitoring()).isFalse();
        assertThat(jdbc.queryForObject("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at)
            VALUES (1, 'A', 1, '2026-12-16 08:00', LOCALTIMESTAMP)
            RETURNING from_monitoring
            """, Boolean.class)).isFalse();

        LocalDateTime time = LocalDateTime.of(2026, 12, 16, 8, 1);
        PatientBgaRecord observed = PatientBgaRecord.builder()
            .pid(1L).deptId("A").bgaCategoryId(1).effectiveTime(time)
            .fromMonitoring(true).modifiedAt(time).isDeleted(false).build();
        entityManager.persist(observed);
        entityManager.flush();
        entityManager.clear();
        assertThat(entityManager.find(PatientBgaRecord.class, observed.getId())
            .getFromMonitoring()).isTrue();
        assertThat(counts().values()).containsOnly(0L);
    }

    @Test
    void batchInsertReturnsOnlyNewDeviceIdsAcrossConflictsAndSoftDeletes() {
        LocalDateTime start = LocalDateTime.of(2026, 12, 16, 8, 30);
        // 首行由其他科室占用，另一批的第一行只有已删记录。不能按返回顺序配对明细。
        jdbc.update("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at, is_deleted)
            VALUES (1, 'B', 1, ?, ?, false), (1, 'B', 1, ?, ?, true)
            """, start, start, start.plusMinutes(500), start);
        List<PatientBgaRecord> batch = IntStream.rangeClosed(0, 500)
            .mapToObj(i -> PatientBgaRecord.builder()
                .pid(1L).deptId("A").bgaCategoryId(1).rawRecordId(1000L + i)
                .effectiveTime(start.plusMinutes(i)).modifiedAt(start).isDeleted(false).build())
            .toList();
        Map<Long, Long> inserted = PatientBgaRecordJdbc.insertDeviceRecords(jdbc, batch);
        assertThat(inserted).hasSize(500).doesNotContainKey(1000L).containsKey(1500L);
        assertThat(PatientBgaRecordJdbc.insertDeviceRecords(jdbc, batch)).isEmpty();
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_bga_records
            WHERE NOT is_deleted AND NOT from_monitoring AND dept_id = 'A'
            """, Long.class)).isEqualTo(500L);
        jdbc.query("SELECT raw_record_id, id FROM patient_bga_records WHERE dept_id = 'A'", rs -> {
            assertThat(inserted).containsEntry(rs.getLong("raw_record_id"), rs.getLong("id"));
        });
    }

    @Test
    void manualCountMatchesLegacyTrimForControlCharactersAndWideSpaces() throws IOException {
        jdbc.update("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, lis_item_code, modified_at)
            VALUES
                (1, 'A', 1, '2026-12-16 08:00:01', chr(9) || chr(31) || ' ', LOCALTIMESTAMP),
                (1, 'A', 1, '2026-12-16 08:00:02', chr(12288), LOCALTIMESTAMP)
            """);
        assertThat(counts()).containsEntry("conflict_records", 2L)
            .containsEntry("manual_records", 1L);
    }

    @Test
    void repeatedMigrationPreservesSourcesReviewAndHistoricalMinutes() throws IOException {
        jdbc.execute("ALTER TABLE pg_temp.patient_bga_records DROP COLUMN from_monitoring");
        // 第一组跨科室但同患者、类别、分钟。下一分钟、不同患者、不同类别和软删行不参与。
        jdbc.update("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, raw_record_id, lis_item_code,
                 reviewed_at, is_deleted, modified_at)
            VALUES
                (1, 'A', 1, '2026-12-16 08:00:01', 9, NULL, NULL, FALSE, LOCALTIMESTAMP),
                (1, 'B', 1, '2026-12-16 08:00:30', NULL, 'GAS', NOW(), FALSE, LOCALTIMESTAMP),
                (1, 'A', 1, '2026-12-16 08:00:59.999999', NULL, ' ', NOW(), FALSE, LOCALTIMESTAMP),
                (1, 'A', 1, '2026-12-16 08:01:00', NULL, NULL, NULL, FALSE, LOCALTIMESTAMP),
                (1, 'A', 1, '2026-12-16 08:01:00', NULL, NULL, NOW(), TRUE, LOCALTIMESTAMP),
                (2, 'A', 1, '2026-12-16 08:00:01', NULL, NULL, NULL, FALSE, LOCALTIMESTAMP),
                (1, 'A', 2, '2026-12-16 08:00:01', NULL, NULL, NULL, FALSE, LOCALTIMESTAMP)
            """);
        List<String> before = originalColumns();
        Map<String, Object> conflicts = counts();
        assertThat(conflicts).containsEntry("conflict_minutes", 1L)
            .containsEntry("conflict_records", 3L)
            .containsEntry("reviewed_minutes", 1L).containsEntry("reviewed_records", 2L)
            .containsEntry("manual_minutes", 1L).containsEntry("manual_records", 1L);

        String migration = sql("migrations/2026-12-16-bga-source.sql");
        jdbc.execute(migration);
        assertThat(originalColumns()).isEqualTo(before);
        assertThat(counts()).isEqualTo(conflicts);
        assertThat(jdbc.queryForList("SELECT from_monitoring FROM patient_bga_records",
            Boolean.class)).hasSize(7).containsOnly(false);

        // 再次迁移不得把新增的观察记录改回手工来源。
        jdbc.update("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, from_monitoring, modified_at)
            VALUES (1, 'A', 1, '2026-12-16 08:01:03', TRUE, LOCALTIMESTAMP)
            """);
        jdbc.execute(migration);
        assertThat(originalColumns().subList(0, before.size())).isEqualTo(before);
        assertThat(counts()).containsEntry("conflict_minutes", 2L)
            .containsEntry("conflict_records", 5L)
            .containsEntry("reviewed_minutes", 1L).containsEntry("reviewed_records", 2L)
            .containsEntry("manual_minutes", 2L).containsEntry("manual_records", 2L);
    }

    private List<String> originalColumns() {
        return jdbc.queryForList("""
            SELECT (to_jsonb(r) - 'from_monitoring')::text
            FROM patient_bga_records r ORDER BY id
            """, String.class);
    }

    private Map<String, Object> counts() throws IOException {
        return jdbc.queryForMap(sql("checks/bga-minute-conflicts.sql"));
    }

    private String sql(String path) throws IOException {
        return new ClassPathResource("config/db/" + path)
            .getContentAsString(StandardCharsets.UTF_8);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager entityManager;
}
