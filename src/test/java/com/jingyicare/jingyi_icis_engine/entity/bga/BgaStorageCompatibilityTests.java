package com.jingyicare.jingyi_icis_engine.entity.bga;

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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordJdbc;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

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
    void batchInsertReturnsTheCategoryMinuteAndIdForBothSourcesAcrossBatches() {
        LocalDateTime start = LocalDateTime.of(2026, 12, 16, 8, 30);
        jdbc.update("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at, is_deleted)
            VALUES (1, 'B', 1, ?, ?, true)
            """, start, start);
        List<PatientBgaRecord> batch = IntStream.rangeClosed(0, 500)
            .mapToObj(i -> PatientBgaRecord.builder()
                .pid(1L).deptId("A").bgaCategoryId(i % 2 + 1)
                .fromMonitoring(i % 2 == 0).lisItemCode(i % 2 == 0 ? null : "GAS")
                .effectiveTime(start.plusMinutes(i / 2)).modifiedAt(start).isDeleted(false).build())
            .toList();
        List<PatientBgaRecordJdbc.Inserted> inserted =
            PatientBgaRecordJdbc.insertSyncedRecords(jdbc, batch);
        assertThat(inserted).hasSize(501).doesNotHaveDuplicates();
        assertThat(jdbc.query("""
            SELECT id, bga_category_id, effective_time FROM patient_bga_records
            WHERE NOT is_deleted AND raw_record_id IS NULL AND dept_id = 'A'
              AND ((bga_category_id = 1 AND from_monitoring AND lis_item_code IS NULL)
                OR (bga_category_id = 2 AND NOT from_monitoring AND lis_item_code = 'GAS'))
            """, (rs, index) -> new PatientBgaRecordJdbc.Inserted(
                rs.getLong(1), rs.getInt(2), rs.getObject(3, LocalDateTime.class))))
            .containsExactlyInAnyOrderElementsOf(inserted);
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

    @ParameterizedTest
    @CsvSource({
        "VARCHAR(255), VARCHAR(255)",
        "VARCHAR(8192), VARCHAR(1024)",
        "VARCHAR, TEXT",
        "TEXT, VARCHAR(4096)",
        "TEXT, TEXT"
    })
    void migratingDetailsToTextPreservesValuesAndNullability(String encodedType, String textType)
        throws IOException {
        createDetailTable();
        assertTextColumns();
        jdbc.execute("""
            ALTER TABLE patient_bga_record_details
                ALTER COLUMN param_value TYPE %s,
                ALTER COLUMN param_value_str TYPE %s
            """.formatted(encodedType, textType));
        // 空编码代表合法的零值，已软删行的空原文和历史修改信息也要保留。
        jdbc.update("""
            INSERT INTO patient_bga_record_details
                (record_id, monitoring_param_code, param_value, param_value_str,
                 is_deleted, modified_by, modified_at)
            VALUES (1, 'PH', '', '0.00', false, 'a', LOCALTIMESTAMP),
                   (1, 'PH', 'AQ==', NULL, true, 'b', LOCALTIMESTAMP)
            """);
        String rows = """
            SELECT to_jsonb(d)::text FROM patient_bga_record_details d ORDER BY id
            """;
        List<String> before = jdbc.queryForList(rows, String.class);
        String migration = sql("migrations/2026-12-16-bga-detail-length.sql");
        jdbc.execute(migration);
        assertTextColumns();
        assertThat(jdbc.queryForList(rows, String.class)).isEqualTo(before);

        // 观察同步使用批量 JDBC 写入，手录和更正也要能通过 JPA 读写超出旧限制的值。
        String text = "𠮷".repeat(2048);
        String encoded = ProtoUtils.encodeGenericValue(
            GenericValuePB.newBuilder().setStrVal(text).build());
        assertThat(encoded.length()).isGreaterThan(8192);
        PatientBgaRecordDetail detail = PatientBgaRecordDetail.builder()
            .recordId(2L).monitoringParamCode("PH").paramValue(encoded).paramValueStr(text)
            .isDeleted(false).modifiedAt(LocalDateTime.of(2026, 12, 16, 8, 30)).build();
        PatientBgaRecordJdbc.insertSyncedDetails(jdbc, List.of(detail));
        detail.setRecordId(3L);
        entityManager.persist(detail);
        entityManager.flush();
        entityManager.clear();

        jdbc.execute(migration);
        assertTextColumns();
        assertThat(jdbc.queryForList(rows, String.class).subList(0, 2)).isEqualTo(before);
        assertThat(entityManager.createQuery("""
            SELECT d FROM PatientBgaRecordDetail d WHERE d.recordId IN (2, 3)
            """, PatientBgaRecordDetail.class).getResultList()).hasSize(2).allSatisfy(row -> {
                assertThat(row.getParamValueStr()).isEqualTo(text);
                assertThat(row.getParamValue()).isEqualTo(encoded);
                assertThat(ProtoUtils.decodeGenericValue(row.getParamValue()).getStrVal())
                    .isEqualTo(text);
            });
    }

    private void createDetailTable() throws IOException {
        String schema = sql("schema.postgresql.sql");
        String ddl = schema.substring(schema.indexOf("CREATE TABLE patient_bga_record_details ("),
            schema.indexOf("CREATE TABLE raw_bga_records ("));
        jdbc.execute("CREATE TEMP TABLE monitoring_params (code VARCHAR(255) PRIMARY KEY)");
        jdbc.execute("INSERT INTO monitoring_params VALUES ('PH')");
        jdbc.execute(ddl.replace("CREATE TABLE patient_bga_record_details",
            "CREATE TEMP TABLE patient_bga_record_details"));
    }

    private void assertTextColumns() {
        assertThat(jdbc.queryForList("""
            SELECT format_type(atttypid, atttypmod)
                || CASE WHEN attnotnull THEN ' NOT NULL' ELSE '' END
            FROM pg_attribute
            WHERE attrelid = 'patient_bga_record_details'::regclass
              AND attname IN ('param_value', 'param_value_str') ORDER BY attname
            """, String.class)).containsExactly("text NOT NULL", "text");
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
