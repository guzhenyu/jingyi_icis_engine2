package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@Transactional
class BgaLisReaderTests extends TestsBase {
    @BeforeEach
    void prepare() {
        patient.setDeptId("bga-lis-reader");
        patient.setHisPatientId("bga-lis-his");
        for (String code : List.of(PH, COPY, NOTE)) {
            TypeEnumPB type = code.equals(NOTE) ? TypeEnumPB.STRING : TypeEnumPB.FLOAT;
            jdbc.update("""
                INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
                VALUES (?, '血气测试项', ?, 0, 9999)
                """, code, ProtoUtils.encodeValueMeta(
                    ValueMetaPB.newBuilder().setValueType(type).build()));
        }
    }

    @Test
    void resolvesRepeatedResultsThenSelectsWholeReportsForAllMappedCategoriesInOneBatch() {
        report("A", START);
        result("A", "PH", "7.5", null);
        result("A", "NOTE", "报告 A", null);
        // B 以采集时间与 A 打平。有效参数一样多，按报告 ID 选 B。
        report("B", null);
        result("B", "PH", "0.00", START.plusSeconds(1));
        result("B", "PH", "7.3", null);
        result("B", "PH", "7.4", START.plusSeconds(1));
        result("B", "NOTE", "报告 B", null);
        // 末尾报告参数更少，不能把其备注拼到 B。
        report("C", END);
        result("C", "NOTE", "报告 C", null);

        Map<BgaMinute, BgaCandidate> selected = readAndCheckSql();
        assertThat(selected).containsOnlyKeys(new BgaMinute(1, START), new BgaMinute(2, START));
        selected.forEach((key, candidate) -> {
            assertThat(candidate.key()).isEqualTo(key);
            assertThat(candidate.recordedAt()).isEqualTo(START);
            assertThat(candidate.lisItemCode()).isEqualTo("GAS");
            assertThat(candidate.details()).extracting(Detail::paramValueStr)
                .containsExactly("0.00", "0.00", "报告 B");
            assertThat(candidate.details().getFirst()).isEqualTo(new Detail(PH, "", "0.00"));
            assertThat(candidate.details().get(1)).isEqualTo(new Detail(COPY, "", "0.00"));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "invalid", "NaN", "Infinity", "1e999"})
    void invalidLatestResultNeverFallsBackOrCreatesAnEmptyCandidate(String text) {
        report("A", START);
        result("A", "PH", "7.40", START);
        result("A", "PH", text, END);
        assertThat(read()).isEmpty();
    }

    @Test
    void honorsTheCurrentHospitalListAndKeepsReportsWithNoStatus() {
        report("A", START);
        result("A", "PH", "7.5", null);
        report("B", END);
        result("B", "PH", "7.6", null);
        result("B", "NOTE", "报告 B", null);
        jdbc.update("UPDATE patient_lis_items SET status='已作废' WHERE report_id='bga-reader-B'");

        assertThat(read().values()).hasSize(2).allSatisfy(candidate ->
            assertThat(candidate.details()).extracting(Detail::paramValueStr).containsOnly("7.5"));
        jdbc.update("UPDATE patient_lis_items SET status='已作废' WHERE report_id='bga-reader-A'");
        assertThat(read()).isEmpty();

        // 自定义名单替换默认值，血气不能再额外按旧默认值过滤一次。
        settings.saveLisVoidedStatusPB(LisConfigPB.newBuilder()
            .addVoidedStatus("已撤回").build(), "bga-reader-test");
        assertThat(read().values()).hasSize(2).allSatisfy(candidate ->
            assertThat(candidate.details()).extracting(Detail::paramValueStr)
                .containsExactly("7.6", "7.6", "报告 B"));
    }

    @Test
    void keepsTheFullNumericResultAndItsOriginalTextOnRepeatedReads() {
        report("A", START);
        String text = "0".repeat(1020) + "7.45";
        result("A", "PH", text, null);
        Map<BgaMinute, BgaCandidate> selected = read();
        assertThat(selected.values()).hasSize(2).allSatisfy(candidate ->
            assertThat(candidate.details()).hasSize(2).allSatisfy(detail -> {
                assertThat(detail.paramValueStr()).isEqualTo(text);
                assertThat(ProtoUtils.decodeGenericValue(detail.paramValue()).getFloatVal())
                    .isEqualTo(7.45f);
            }));
        assertThat(read()).isEqualTo(selected);
        assertThat(jdbc.queryForObject(
            "SELECT result_str FROM patient_lis_results WHERE report_id='bga-reader-A'",
            String.class)).isEqualTo(text);
    }

    @Test
    void keepsAll1024FourByteCharactersInOriginalAndEncodedValues() {
        report("A", START);
        String text = "𠮷".repeat(1024);
        result("A", "NOTE", text, null);
        assertThat(read().values()).hasSize(2).allSatisfy(candidate ->
            assertThat(candidate.details()).singleElement().satisfies(detail -> {
                assertThat(detail.paramValueStr()).isEqualTo(text);
                assertThat(ProtoUtils.decodeGenericValue(detail.paramValue()).getStrVal())
                    .isEqualTo(text);
            }));
    }

    private Map<BgaMinute, BgaCandidate> read() {
        return reader.read(patient, Map.of(1, "GAS", 2, "GAS"),
            Map.of("PH", List.of(PH, COPY), "NOTE", List.of(NOTE)), START, END);
    }

    private Map<BgaMinute, BgaCandidate> readAndCheckSql() {
        Logger orm = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Logger jdbcLog = (Logger) LoggerFactory.getLogger(JdbcTemplate.class);
        Level ormLevel = orm.getLevel();
        Level jdbcLevel = jdbcLog.getLevel();
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        orm.addAppender(logs);
        jdbcLog.addAppender(logs);
        try {
            orm.setLevel(Level.DEBUG);
            jdbcLog.setLevel(Level.DEBUG);
            Map<BgaMinute, BgaCandidate> result = read();
            List<String> sql = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .map(q -> q.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")).toList();
            assertThat(sql).filteredOn(q -> q.contains("patient_lis_items")
                || q.contains("patient_lis_results")).singleElement().asString()
                .contains("from patient_lis_items", "join patient_lis_results");
            assertThat(sql).filteredOn(q -> q.contains(" from monitoring_params ")).hasSize(1);
            assertThat(sql).filteredOn(q -> q.contains(" from dept_monitoring_params ")).hasSize(1);
            assertThat(sql).filteredOn(q -> q.contains(" from system_settings "))
                .hasSizeLessThanOrEqualTo(1);
            return result;
        } finally {
            orm.setLevel(ormLevel);
            jdbcLog.setLevel(jdbcLevel);
            orm.detachAppender(logs);
            jdbcLog.detachAppender(logs);
            logs.stop();
        }
    }

    private void report(String id, LocalDateTime approval) {
        jdbc.update("""
            INSERT INTO patient_lis_items
                (report_id, his_pid, lis_item_code, auth_time, collect_time)
            VALUES (?, ?, 'GAS', ?, ?)
            """, "bga-reader-" + id, patient.getHisPatientId(), approval, START);
    }

    private void result(String id, String code, String value, LocalDateTime approval) {
        jdbc.update("""
            INSERT INTO patient_lis_results
                (report_id, external_param_code, result_str, auth_time, modified_at, is_deleted)
            VALUES (?, ?, ?, ?, now(), false)
            """, "bga-reader-" + id, code, value, approval);
    }

    private static final String PH = "bga-reader-ph";
    private static final String COPY = "bga-reader-copy";
    private static final String NOTE = "bga-reader-note";
    private static final LocalDateTime START = LocalDateTime.of(2026, 1, 8, 10, 30);
    private static final LocalDateTime END = BgaMinute.endInclusive(START);
    private final PatientRecord patient = new PatientRecord();
    @Autowired private BgaLisReader reader;
    @Autowired private SettingsStore settings;
    @Autowired private JdbcTemplate jdbc;
}
