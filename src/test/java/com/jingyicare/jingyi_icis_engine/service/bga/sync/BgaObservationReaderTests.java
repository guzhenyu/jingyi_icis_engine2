package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaObservationReader.InvalidObservation;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@Transactional
class BgaObservationReaderTests extends TestsBase {
    @BeforeEach
    void prepare() {
        patient = new PatientRecord();
        patient.setDeptId(DEPT);
        patient.setId(newPatient());
        for (String code : List.of(HIDDEN, SHOWN, REMOVED)) {
            jdbc.update("""
                INSERT INTO monitoring_params(code, name, type_pb, balance_type, display_order)
                VALUES (?, '观察血气参数', ?, 0, 9999)
                """, code, ProtoUtils.encodeValueMeta(
                    ValueMetaTestUtils.newValueMetaFloat(1, false)));
        }
        jdbc.update("""
            INSERT INTO bga_params
                (dept_id, monitoring_param_code, display_order, enabled, is_deleted, modified_at)
            VALUES (?, ?, 1, FALSE, FALSE, ?), (?, ?, 2, TRUE, FALSE, ?),
                   (?, ?, 3, TRUE, TRUE, ?), (?, ?, 1, TRUE, FALSE, ?)
            """, DEPT, HIDDEN, NOW, DEPT, SHOWN, NOW,
            DEPT, REMOVED, NOW, DEPT + "-2", REMOVED, NOW);
    }

    @Test
    void selectsLatestModificationThenLargestIdPerCodeWithinEachWholeMinute() {
        long pid = patient.getId();
        // 起始整分的设备值更新，旧的人工值即使检测时间靠后、ID 更大也不优先。
        observation(pid, HIDDEN, START, NOW, single(0), "0.00", "dev-1", false);
        observation(pid, HIDDEN, START.plusSeconds(55), NOW.minusNanos(1_000),
            "!", "损坏的历史值", "manual", false);
        observation(pid, HIDDEN, START.plusSeconds(57), NOW.plusSeconds(1),
            "!", "已删除", "manual", true);
        // 修改时间相同，最大 ID 的历史行检测时刻更早。
        observation(pid, SHOWN, START.plusSeconds(50), NOW, single(1), "1", "manual", false);
        observation(pid, SHOWN, START.plusSeconds(1), NOW, single(7.4f), "07.400", "dev-2", false);
        String original = "𠮷".repeat(255);
        observation(pid, SHOWN, END.plusMinutes(1).minusNanos(1_000), NOW,
            single(2), original, "manual", false);
        observation(pid, SHOWN, START.minusNanos(1_000), NOW, "!", "过早", "manual", false);
        observation(pid, SHOWN, END.plusMinutes(1), NOW, "!", "过晚", "manual", false);
        observation(pid, REMOVED, START, NOW, "!", "本科已删", "manual", false);
        observation(newPatient(), SHOWN, START, NOW, "!", "另一患者", "manual", false);
        List<String> before = sourceRows();

        Map<BgaMinute, BgaCandidate> selected =
            reader.read(patient, 2, START.plusSeconds(18), END, NOW);

        BgaMinute first = new BgaMinute(2, START);
        BgaMinute last = new BgaMinute(2, END);
        assertThat(selected.keySet()).containsExactly(first, last);
        BgaCandidate candidate = selected.get(first);
        assertThat(candidate.key()).isEqualTo(first);
        assertThat(candidate.fromMonitoring()).isTrue();
        assertThat(candidate.lisItemCode()).isNull();
        assertThat(candidate.recordedAt()).isEqualTo(NOW);
        assertThat(candidate.details()).containsExactly(
            new Detail(HIDDEN, encodedValue(0), "0.00"),
            new Detail(SHOWN, encodedValue(7.4f), "07.400"));
        assertThat(selected.get(last).details()).containsExactly(
            new Detail(SHOWN, encodedValue(2), original));
        assertThat(sourceRows()).isEqualTo(before);
        assertThat(bgaCount()).isZero();
    }

    @ParameterizedTest
    @MethodSource("invalidValues")
    void rejectsWholeReadWhenLatestValueIsInvalidAndNamesParameter(String invalid) {
        long pid = patient.getId();
        observation(pid, HIDDEN, START, NOW, single(1), "1", "manual", false);
        observation(pid, SHOWN, END, NOW, single(2), "2", "manual", false);
        observation(pid, SHOWN, END.plusSeconds(3), NOW.plusSeconds(1),
            invalid, "99.999", "dev-3", false);
        List<String> before = sourceRows();

        assertThatThrownBy(() -> reader.read(patient, 1, START, END, NOW))
            .isInstanceOf(InvalidObservation.class)
            .hasMessageContaining("观察血气参数").hasMessageContaining(SHOWN)
            .hasMessageNotContaining("99.999");
        assertThat(sourceRows()).isEqualTo(before);
        assertThat(bgaCount()).isZero();
    }

    @Test
    void distinguishesEmptyWindowFromMissingParametersOrInvalidCategory() {
        assertThat(reader.read(patient, 1, START, END, NOW)).isEmpty();
        assertThatThrownBy(() -> reader.read(patient, 0, START, END, NOW))
            .isInstanceOf(InvalidObservation.class).hasMessageContaining("类别");
        jdbc.update("UPDATE bga_params SET is_deleted = TRUE WHERE dept_id = ?", DEPT);
        assertThatThrownBy(() -> reader.read(patient, 1, START, END, NOW))
            .isInstanceOf(InvalidObservation.class).hasMessageContaining("血气参数");
    }

    private static List<String> invalidValues() {
        GenericValuePB one = GenericValuePB.newBuilder().setFloatVal(1).build();
        MonitoringValuePB multi = MonitoringValuePB.newBuilder().addValues(one).build();
        // 损坏、缺单值、多选、同时存在单值及多选，均不能生成血气。
        return List.of("!", "", single(Float.NaN), single(Float.POSITIVE_INFINITY),
            single(Float.NEGATIVE_INFINITY), ProtoUtils.encodeMonitoringValue(multi),
            ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
                .setValue(GenericValuePB.newBuilder().setStrVal("7.43%")).build()),
            ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
                .setValue(one.toBuilder().setStrVal("1")).build()),
            ProtoUtils.encodeMonitoringValue(multi.toBuilder().setValue(one).build()));
    }

    @Test
    void numericTextPreservesTheSeparateRawTextAndSupportsZeroAndNegativeValues() {
        String f = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setStrVal("-1.25")).build());
        String zero = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setStrVal("0.00")).build());
        observation(patient.getId(), HIDDEN, START, NOW, f, "原文 -1.250", "manual", false);
        observation(patient.getId(), SHOWN, START, NOW, zero, "0.00", "manual", false);
        assertThat(reader.read(patient, 1, START, END, NOW).values()).singleElement()
            .satisfies(row -> assertThat(row.details()).containsExactly(
                new Detail(HIDDEN, encodedValue(-1.25f), "原文 -1.250"),
                new Detail(SHOWN, "", "0.00")));
    }

    @ParameterizedTest
    @CsvSource({
        "INT32, +2147483647, 2147483648",
        "INT64, -9223372036854775808, -9223372036854775809",
        "FLOAT, 1.25e-2, 1e39",
        "DOUBLE, -1.125e25, 1e309"
    })
    void parsesNumericTextInTheTargetRangeOnly(TypeEnumPB type, String valid, String invalid) {
        ValueMetaPB meta = ValueMetaPB.newBuilder().setValueType(type).build();
        jdbc.update("INSERT INTO dept_monitoring_params (dept_id, code, type_pb) VALUES (?, ?, ?)",
            DEPT, SHOWN, ProtoUtils.encodeValueMeta(meta));
        String value = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setStrVal(valid)).build());
        observation(patient.getId(), SHOWN, START, NOW, value, valid, "manual", false);
        GenericValuePB converted = switch (type) {
            case INT32 -> GenericValuePB.newBuilder().setInt32Val(Integer.MAX_VALUE).build();
            case INT64 -> GenericValuePB.newBuilder().setInt64Val(Long.MIN_VALUE).build();
            case FLOAT -> GenericValuePB.newBuilder().setFloatVal(0.0125f).build();
            case DOUBLE -> GenericValuePB.newBuilder().setDoubleVal(-1.125e25).build();
            default -> throw new AssertionError(type);
        };
        assertThat(reader.read(patient, 1, START, END, NOW).values()).singleElement()
            .satisfies(row -> assertThat(row.details()).containsExactly(
                new Detail(SHOWN, ProtoUtils.encodeGenericValue(converted), valid)));
        int second = 0;
        for (String text : List.of(invalid, "1e-500", "NaN", "Infinity", "0x10", "-1 mmol/L")) {
            String encoded = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
                .setValue(GenericValuePB.newBuilder().setStrVal(text)).build());
            // 不从格式化原文 7 取值。异常项即使在最后一分钟也会取消整个读取。
            observation(patient.getId(), SHOWN, END.plusSeconds(second++), NOW, encoded,
                "7", "manual", false);
            assertThatThrownBy(() -> reader.read(patient, 1, START, END, NOW))
                .isInstanceOf(InvalidObservation.class).hasMessageContaining(SHOWN);
        }
    }

    @Test
    void acceptsSingleValueLargerThanTheOldEncodedLimit() {
        // 科室的有效字典覆盖全局 FLOAT，原文按 STRING 保存。
        jdbc.update("INSERT INTO dept_monitoring_params (dept_id, code, type_pb) VALUES (?, ?, ?)",
            DEPT, SHOWN, ProtoUtils.encodeValueMeta(
                ValueMetaPB.newBuilder().setValueType(TypeEnumPB.STRING).build()));
        GenericValuePB value = GenericValuePB.newBuilder().setStrVal("字".repeat(200)).build();
        String encoded = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(value).build());
        observation(patient.getId(), SHOWN, START, NOW, encoded, value.getStrVal(),
            "manual", false);
        assertThat(reader.read(patient, 1, START, END, NOW).values()).singleElement()
            .satisfies(row -> assertThat(row.details()).containsExactly(
                new Detail(SHOWN, ProtoUtils.encodeGenericValue(value), value.getStrVal())));
    }

    private static String single(float value) {
        return ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build());
    }

    private static String encodedValue(float value) {
        return ProtoUtils.encodeGenericValue(
            GenericValuePB.newBuilder().setFloatVal(value).build());
    }

    private long newPatient() {
        return jdbc.queryForObject("INSERT INTO patient_records (dept_id) VALUES (?) RETURNING id",
            Long.class, DEPT);
    }

    private void observation(
        long pid, String code, LocalDateTime effective, LocalDateTime modified,
        String value, String text, String source, boolean deleted
    ) {
        jdbc.update("""
            INSERT INTO patient_monitoring_records (
                pid, dept_id, monitoring_param_code, effective_time, modified_at,
                param_value, param_value_str, source, is_deleted
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, pid, DEPT, code, effective, modified, value, text, source, deleted);
    }

    private List<String> sourceRows() {
        return jdbc.queryForList("""
            SELECT to_jsonb(r)::text FROM patient_monitoring_records r WHERE pid = ? ORDER BY id
            """, String.class, patient.getId());
    }

    private int bgaCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM patient_bga_records WHERE pid = ?",
            Integer.class, patient.getId());
    }

    private static final String DEPT = "bga-observation-test";
    private static final String HIDDEN = "bga-observation-z";
    private static final String SHOWN = "bga-observation-a";
    private static final String REMOVED = "bga-observation-removed";
    private static final LocalDateTime START = LocalDateTime.of(2026, 1, 15, 0, 30);
    private static final LocalDateTime END = START.plusMinutes(1);
    private static final LocalDateTime NOW = END.plusSeconds(31).plusNanos(456_789_000);

    private PatientRecord patient;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BgaObservationReader reader;
}
