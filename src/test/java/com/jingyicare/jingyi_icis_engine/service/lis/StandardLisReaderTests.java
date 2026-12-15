package com.jingyicare.jingyi_icis_engine.service.lis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.lis.StandardLisResults.Match;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

class StandardLisReaderTests extends TestsBase {
    @BeforeEach
    void prepare() {
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            29390L, PatientEnums.ADMISSION_STATUS_ADMITTED, "lis-standard");
        patient.setId(null);
        pid = patients.save(patient).getId();
        jdbc.update("""
            INSERT INTO lis_params (param_code, param_name, display_order, external_param_code)
            VALUES ('std-k', '钾', 1, ' K , K001, K '), ('std-alt', '钾2', 2, 'K001,K'),
                   ('std-none', '无结果', 3, 'X'), ('std-blank', '无映射', 4, ' , ')
            """);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM patient_lis_results WHERE report_id LIKE 'std-lis-%'");
        jdbc.update("DELETE FROM patient_lis_items WHERE report_id LIKE 'std-lis-%'");
        jdbc.update("""
            DELETE FROM lis_params WHERE param_code IN ('std-k','std-alt','std-none','std-blank')
            """);
        patients.deleteById(pid);
    }

    @Test
    void filtersByResultTimeBeforeSelectingExternalCodesPerReport() {
        report("A", START.minusMinutes(10));
        result("A", "K", START.minusMinutes(10), "过早");
        long first = result("A", "K001", START.plusMinutes(10), "1");
        report("B", START);
        long second = result("B", "K", START.plusMinutes(10), "2");
        result("B", "K", START.plusMinutes(40), "3");
        result("B", "K001", START.plusMinutes(50), "4");
        report("C", START);
        result("C", "K", END, "终点");
        report("D", START);
        result("D", "K", START.plusMinutes(20), "<0.1");
        result("D", "K001", START.plusMinutes(25), "0.2");

        StandardLisResults all = readBatchAndCheckQueries();
        assertThat(all.unknownCodes()).containsExactly("std-unknown");
        assertThat(all.unmappedCodes()).containsExactly("std-blank");
        assertThat(all.byCode().keySet()).containsExactlyInAnyOrder("std-k", "std-alt", "std-none");
        assertThat(all.byCode().get("std-none")).isEmpty();
        List<Match> matches = all.byCode().get("std-k");
        assertThat(matches).extracting(m -> m.result().getResultStr())
            .containsExactly("1", "2", "<0.1", "3");
        assertThat(matches.getFirst().reportAuthTimeUtc()).isEqualTo(START.minusMinutes(10));
        assertThat(matches.getFirst().effectiveTimeUtc()).isEqualTo(START.plusMinutes(10));
        assertThat(matches.getFirst().result().getId()).isEqualTo(first);
        assertThat(matches.get(1).result().getId()).isEqualTo(second);
        assertThat(matches.get(2).result().getUnit()).isEqualTo("mg/dL");
        assertThat(all.byCode().get("std-alt")).extracting(m -> m.result().getResultStr())
            .containsExactly("1", "0.2", "4");

        jdbc.update("UPDATE lis_params SET external_param_code=? WHERE param_code='std-k'",
            "K001,K");
        assertThat(readBatchAndCheckQueries().byCode().get("std-k"))
            .isEqualTo(all.byCode().get("std-alt"));
    }

    @Test
    void fallsBackToReportApprovalOnlyAndExcludesWithdrawnAndOtherPatients() {
        report("start", START);
        result("start", "K", null, "报告时间");
        report("collect", null);
        result("collect", "K", null, "仅采集时间");
        LocalDateTime inside = END.minusNanos(1000);
        result("collect", "K", inside, "结果时间");
        report("withdrawn", START);
        long deleted = result("withdrawn", "K", START, "撤回");
        jdbc.update("UPDATE patient_lis_results SET is_deleted = true WHERE id=?", deleted);
        result("withdrawn", "K001", START, "次选");
        report("other", START);
        result("other", "K", START, "其他患者");
        jdbc.update("UPDATE patient_lis_items SET his_pid=? WHERE report_id='std-lis-other'",
            "other");

        List<Match> matches = readBatchAndCheckQueries().byCode().get("std-k");
        assertThat(matches).extracting(m -> m.result().getResultStr())
            .containsExactly("报告时间", "次选", "结果时间");
        assertThat(matches.getFirst().result().getAuthTimeIso8601()).isEmpty();
        assertThat(matches.getFirst().effectiveTimeUtc()).isEqualTo(START);
        assertThat(matches.getLast().effectiveTimeUtc()).isEqualTo(inside);
        assertThat(matches.getLast().reportAuthTimeUtc()).isNull();
        assertThat(matches.getLast().collectTimeUtc()).isEqualTo(START);
    }

    @Test
    void errorsAndMissingPatientAreNotEmptyResults() {
        assertThatThrownBy(() -> reader.readByStandardCodes(pid, END, END, Set.of("std-k")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reader.readByStandardCodes(-1L, START, END, Set.of("std-k")))
            .isInstanceOf(NoSuchElementException.class);
        assertThat(reader.readByStandardCodes(pid, START, END, Set.of()).byCode()).isEmpty();
    }

    @Test
    void repeatedResultIdsAreDeduplicatedBeforeSharingResultsBetweenCodes() {
        PatientLisResultPB row = PatientLisResultPB.newBuilder().setId(9).setReportId("A")
            .setExternalParamCode("K").setAuthTimeIso8601("2026-12-15T08:00:00Z").build();
        PatientLisItemPB report = PatientLisItemPB.newBuilder().setReportId("A")
            .addResults(row).addResults(row).addResults(row.toBuilder().setId(7)).build();
        Map<String, List<String>> mapping = Map.of("A", List.of("K"), "B", List.of("K"));
        StandardLisResults result = StandardLisReader.select(mapping.keySet(), mapping,
            List.of(report));
        assertThat(result.byCode().get("A")).extracting(m -> m.result().getId())
            .containsExactly(7L, 9L);
        assertThat(result.byCode().get("B")).isEqualTo(result.byCode().get("A"));
    }

    private StandardLisResults readBatchAndCheckQueries() {
        Logger orm = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Logger sql = (Logger) LoggerFactory.getLogger(JdbcTemplate.class);
        Level ormLevel = orm.getLevel();
        Level sqlLevel = sql.getLevel();
        ListAppender<ILoggingEvent> statements = new ListAppender<>();
        statements.start();
        orm.addAppender(statements);
        sql.addAppender(statements);
        StandardLisResults results;
        try {
            orm.setLevel(Level.DEBUG);
            sql.setLevel(Level.DEBUG);
            results = reader.readByStandardCodes(pid, START, END,
                Set.of("std-k", "std-alt", "std-blank", "std-unknown", "std-none"));
        } finally {
            orm.setLevel(ormLevel);
            sql.setLevel(sqlLevel);
            orm.detachAppender(statements);
            sql.detachAppender(statements);
            statements.stop();
        }
        List<String> queries = statements.list.stream().map(ILoggingEvent::getFormattedMessage)
            .map(query -> query.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")).toList();
        assertThat(queries).filteredOn(q -> q.contains(" from patient_records ")).hasSize(1);
        assertThat(queries).filteredOn(q -> q.contains(" from lis_params ")).hasSize(1);
        assertThat(queries).filteredOn(q -> q.contains(" from patient_lis_items ")).hasSize(1);
        assertThat(queries).filteredOn(q -> q.contains("patient_lis_results")).hasSize(1);
        assertThat(queries).noneMatch(q -> q.contains("external_lis_params"));
        return results;
    }

    private void report(String id, LocalDateTime approval) {
        jdbc.update("""
            INSERT INTO patient_lis_items (report_id, his_pid, auth_time, collect_time)
            VALUES (?, 'hisPatientId29390', ?, ?)
            """, "std-lis-" + id, approval, START);
    }

    private long result(String id, String code, LocalDateTime approval, String value) {
        return jdbc.queryForObject("""
            INSERT INTO patient_lis_results (report_id, external_param_code, auth_time,
                result_str, unit, modified_at, is_deleted)
            VALUES (?, ?, ?, ?, 'mg/dL', now(), false) RETURNING id
            """, Long.class, "std-lis-" + id, code, approval, value);
    }

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 15, 8, 0);
    private static final LocalDateTime END = START.plusHours(1);
    private long pid;
    @Autowired private PatientRecordRepository patients;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private StandardLisReader reader;
}
