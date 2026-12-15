package com.jingyicare.jingyi_icis_engine.service.lis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.jingyicare.jingyi_icis_databridge.grpc.AddPatientLisResultReq;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientLisResultsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.LisTimeValuePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.OverviewLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.OverviewLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.ExternalLisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.lis.LisResultFormatter.Reading;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class LisServiceTests extends TestsBase {
    @Test
    void displaysSameNameReportsByIndicatorOrReportWithoutWritingSourceOrDictionary() {
        transaction.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long pid = jdbc.queryForObject("""
                INSERT INTO patient_records (his_mrn, his_patient_id, dept_id)
                VALUES ('lis-page', 'lis-page', 'lis-page') RETURNING id
                """, Long.class);
            jdbc.update("""
                INSERT INTO patient_lis_items
                    (report_id, his_pid, lis_item_name, auth_time, collect_time)
                VALUES ('page-A', 'lis-page', '电解质', NULL, ?),
                       ('page-B', 'lis-page', '电解质', ?, NULL),
                       ('page-X', 'lis-page', NULL, ?, NULL),
                       ('page-Y', 'lis-page', '   ', ?, NULL)
                """, START, END, START, START);
            jdbc.update("""
                INSERT INTO patient_lis_results (report_id, external_param_code, result_str,
                    auth_time, modified_at, unit, is_deleted)
                VALUES ('page-A','page-K','3', NULL, ?, 'mmol/L', false),
                       ('page-A','page-Na','<0.1', NULL, ?, 'mmol/L', false),
                       ('page-B','page-K','0', ?, ?, 'mmol/L', false),
                       ('page-B','page-K','4', NULL, ?, 'mmol/L', false),
                       ('page-B','page-K','99', ?, ?, 'mmol/L', true),
                       ('page-X','page-K','88', NULL, ?, 'mmol/L', false),
                       ('page-Y','page-K','77', NULL, ?, 'mmol/L', false)
                """, START, START, END.plusNanos(1000), END, END, END.plusHours(1),
                END, START, START);
            GetPatientLisResultsResp response = service.getPatientLisResults("""
                {"pid":"%d","queryStartIso8601":"2026-12-15T08:00Z",
                 "queryEndIso8601":"2026-12-15T10:00Z"}
                """.formatted(pid));
            assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertThat(response.getItemCount()).isOne();
            OverviewLisItemPB group = response.getItem(0);
            assertThat(group.getResultCount()).isEqualTo(2);
            OverviewLisResultPB k = group.getResult(0);
            assertThat(k.getReportId()).isEqualTo("page-B");
            assertThat(k.getResultValueStr()).isEqualTo("0");
            assertThat(k.getTimeSource()).isEqualTo("RESULT");
            assertThat(LisMapper.time(k.getRecordedAtIso8601())).isEqualTo(END.plusNanos(1000));
            assertThat(k.getHisResultList()).extracting(LisTimeValuePB::getValueStr)
                .containsExactly("0", "4", "3");
            OverviewLisResultPB na = group.getResult(1);
            assertThat(na.getReportId()).isEqualTo("page-A");
            assertThat(na.getTimeSource()).isEqualTo("COLLECT");
            assertThat(na.getResultValueStr()).isEqualTo("<0.1");
            assertThat(na.getHisResultCount()).isZero();

            PatientRecord patient = new PatientRecord();
            assertThat(service.nursingReports(patient, START, END)).isEmpty();
            patient.setHisPatientId("lis-page");
            List<OverviewLisItemPB> reports = service.nursingReports(patient, START, END);
            assertThat(reports).extracting(OverviewLisItemPB::getReportId)
                .containsExactly("page-B", "page-A");
            assertThat(reports.getFirst().getTimeSource()).isEqualTo("REPORT");
            assertThat(reports.getFirst().getResultList())
                .extracting(OverviewLisResultPB::getResultId).hasSize(2).doesNotHaveDuplicates();
            assertThat(reports.getLast().getTimeSource()).isEqualTo("COLLECT");
            assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM external_lis_params WHERE param_code IN ('page-K','page-Na')
                """, Integer.class)).isZero();
            assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM patient_lis_items
                WHERE report_id = 'page-A' AND auth_time IS NULL
                """, Integer.class)).isOne();
            assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM patient_lis_results
                WHERE report_id = 'page-A' AND auth_time IS NULL
                """, Integer.class)).isEqualTo(2);
        });
    }

    @Test
    void usesOnlyWholeMissingRangesAndKeepsTextFlagsAndUnits() {
        LisResultFormatter formatter = formatter();
        PatientLisResultPB.Builder result = reading("阴性", " mmol/L ").setNormalMaxStr("0")
            .setAlarmFlag("低").setDangerFlag("危");
        OverviewLisResultPB value = formatter.result(new Reading(result.build(), START,
            "RESULT")).build();
        assertThat(value.getNormalMaxStr()).isEqualTo("0");
        assertThat(value.hasNormalMin()).isFalse();
        assertThat(value.getDangerMinStr()).isEqualTo("1");
        assertThat(value.getDangerMaxStr()).isEqualTo("9");
        assertThat(value.getResultValueStr()).isEqualTo("阴性");
        assertThat(value.getResultValue().getStrVal()).isEqualTo("阴性");
        assertThat(value.getResultUnit()).isEqualTo(" mmol/L ");
        assertThat(value.getAlarmFlag()).isEqualTo("低");
        assertThat(value.getDangerFlag()).isEqualTo("危");
        result.clearNormalMaxStr().setDangerMinStr("2");
        value = formatter.result(new Reading(result.build(), START, "RESULT")).build();
        assertThat(value.getNormalMinStr()).isEqualTo("3");
        assertThat(value.getNormalMaxStr()).isEqualTo("5");
        assertThat(value.getDangerMinStr()).isEqualTo("2");
        assertThat(value.hasDangerMax()).isFalse();
        for (String unit : List.of("", "mg/dL", "MMOL/L")) {
            result.clearDangerMinStr().setUnit(unit);
            value = formatter.result(new Reading(result.build(), START, "RESULT")).build();
            assertThat(value.getResultUnit()).isEqualTo(unit);
            assertThat(value.hasNormalMin()).isFalse();
            assertThat(value.hasDangerMax()).isFalse();
        }
    }

    @Test
    void trendsUseOnlyThreeComparableNumbersAndBreakOnLatestText() {
        PatientLisItemPB.Builder report = PatientLisItemPB.newBuilder().setLisItemName("生化")
            .setAuthTimeIso8601(TimeUtils.toIso8601String(START, "UTC"));
        for (String raw : List.of("1", "2", "3", "4", "<5", "6")) {
            report.addResults(reading(raw, raw.equals("4") ? "mg/dL" : "mmol/L")
                .setId(report.getResultsCount() + 1));
        }
        OverviewLisResultPB latest = LisOverviewAssembler.forDoctor(
            List.of(report.build()), formatter()).getFirst().getResult(0);
        assertThat(latest.getHisResultList()).extracting(LisTimeValuePB::getValueStr)
            .containsExactly("6", "3", "2");
        report.addResults(reading("阴性", "mmol/L").setId(10));
        assertThat(LisOverviewAssembler.forDoctor(List.of(report.build()), formatter())
            .getFirst().getResult(0).getHisResultList()).isEmpty();
    }

    @Test
    void readsLegacyRpcPayloadAndKeepsDatabasePrecision() throws Exception {
        // 旧 RPC 中仅含结果 ID 和报告 ID 的二进制报文。
        byte[] old = {10, 5, 8, 7, 18, 1, 65};
        PatientLisResultPB result = AddPatientLisResultReq.parseFrom(old).getPatientLisResult();
        assertThat(result.getId()).isEqualTo(7L);
        assertThat(result.getReportId()).isEqualTo("A");
        assertThat(result.getModifiedAtIso8601()).isEmpty();
        String version = "2026-12-15T00:00:00.123456Z";
        PatientLisResultPB updated = result.toBuilder().setModifiedAtIso8601(version).build();
        assertThat(PatientLisResultPB.parseFrom(updated.toByteArray()).getModifiedAtIso8601())
            .isEqualTo(version);
    }

    private static PatientLisResultPB.Builder reading(String value, String unit) {
        return PatientLisResultPB.newBuilder().setExternalParamCode("K")
            .setResultStr(value).setUnit(unit);
    }

    private static LisResultFormatter formatter() {
        ExternalLisParamPB param = ExternalLisParamPB.newBuilder().setValueMeta(
            ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT).setUnit("mmol/L")
                .setLowerLimit(GenericValuePB.newBuilder().setFloatVal(3))
                .setUpperLimit(GenericValuePB.newBuilder().setFloatVal(5)))
            .setDangerMin(GenericValuePB.newBuilder().setFloatVal(1))
            .setDangerMax(GenericValuePB.newBuilder().setFloatVal(9)).build();
        return new LisResultFormatter(Map.of("K", param), "UTC");
    }

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 15, 8, 0);
    private static final LocalDateTime END = START.plusHours(2);
    @Autowired private PatientLisService service;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transaction;
}
