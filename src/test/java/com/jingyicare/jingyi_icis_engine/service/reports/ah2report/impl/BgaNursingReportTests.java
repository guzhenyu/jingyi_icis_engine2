package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import static com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkFieldDataPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.ParamColMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TableCommonPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TextStylePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.DoctorFactorService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PageData;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PdfContext;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportDataProvider;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.*;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaNursingReportTests extends TestsBase {
    @BeforeEach
    void prepare() {
        start = TimeUtils.getUtcFromLocalDateTime(DAY.atTime(8, 0), config.getZoneId());
        end = TimeUtils.getUtcFromLocalDateTime(DAY.plusDays(1).atTime(8, 0), config.getZoneId());
        pid = seedPatient(start);
        for (String code : List.of(
            BGA_LAC, BGA_PH, BGA_PO2, BGA_PCO2, MP_BLOOD_GLUCOSE, MP_RESPIRATORY_RATE
        )) {
            int count = jdbc.update("""
                INSERT INTO monitoring_params
                    (code, name, type_pb, balance_type, display_order)
                VALUES (?, '血气测试', ?, 0, 9999) ON CONFLICT (code) DO NOTHING
                """, code, ProtoUtils.encodeValueMeta(
                    ValueMetaTestUtils.newValueMetaFloat(1, false)));
            if (count == 1) inserted.add(code);
        }
    }

    @AfterEach
    void cleanup() {
        jdbc.update("""
            DELETE FROM patient_bga_record_details WHERE record_id IN
                (SELECT id FROM patient_bga_records WHERE pid = ?)
            """, pid);
        jdbc.update("DELETE FROM patient_bga_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_scores WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM accounts WHERE account_id = ?", DEPT);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("""
            DELETE FROM dept_monitoring_group_params WHERE dept_monitoring_group_id IN
                (SELECT id FROM dept_monitoring_groups WHERE dept_id = ?)
            """, DEPT);
        jdbc.update("DELETE FROM dept_monitoring_groups WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM dept_monitoring_params WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?)",
            LockKeys.deptMonitoringGroup(DEPT), LockKeys.patientSnapshot(pid),
            LockKeys.patientMonitoringRecord(pid), LockKeys.medicationOrderGroup(pid));
        for (String code : inserted) {
            jdbc.update("DELETE FROM monitoring_params WHERE code = ?", code);
        }
    }

    @Test
    void reconcileMonitoringDayWithBothTemplatesCompactReportAndArterialHistory() throws IOException {
        LocalDateTime minute = start.plusHours(1);
        LocalDateTime earlier = minute.plusSeconds(3);
        LocalDateTime later = minute.plusSeconds(47);
        try (PDDocument document = new PDDocument(); InputStream font = resources
            .getResource(properties.getAh2().getFont()).getInputStream()) {
            long signed = ph(start, 1, "07.100");
            sign(signed, earlier);
            long damaged = record(start.plusMinutes(1), 1);
            detail(damaged, BGA_LAC, "", "0.00");
            detail(damaged, BGA_PH, "!", "待复查");
            // 同分钟冲突故意按检测时间倒序插入。另有一条静脉血和下一监测日的首条。
            ph(later, 1, "07.500");
            ph(earlier, 1, "07.300");
            ph(start.plusHours(2), 2, "07.600");
            long boundary = ph(end, 1, "07.400");

            List<PatientBgaRecordPB> day = assertSnapshot(boundary);
            assertArterialHistory(earlier, later);
            // 直接写入不触发业务失效。三个护理单若重读血气主表，都会多出这份报告。
            ph(start.plusHours(3), 1, "07.800");
            assertCompact(day);
            PDType0Font pdfFont = PDType0Font.load(document, font);
            String payloadQuery =
                "SELECT payload FROM patient_snapshots WHERE pid = ? AND statistics_date = ?";
            String payload = jdbc.queryForObject(payloadQuery, String.class, pid, DAY);
            assertThat(payload).isNotBlank();
            // 安徽二院按 [班首 + 1 分钟, 班末] 读取，休宁按 [班首, 班末) 读取后按分钟分行。
            assertPrinted(anhui, pdfFont, List.of(later, start.plusHours(2), end),
                List.of(7.5, 7.6, 7.4));
            assertThat(jdbc.queryForObject(payloadQuery, String.class, pid, DAY))
                .isEqualTo(payload);
            assertPrinted(xiuning, pdfFont, List.of(start, minute, start.plusHours(2)),
                List.of(7.1, 7.5, 7.6));
            assertThat(jdbc.queryForObject("""
                SELECT recorded_by IS NULL AND recorded_at IS NULL
                FROM patient_bga_records WHERE id = ?
                """, Boolean.class, damaged)).isTrue();
        }
    }

    @Test
    void bothTemplatesPrintHistoricalRespiratoryRatesWithFloatMetadata() throws IOException {
        jdbc.update("""
            INSERT INTO dept_monitoring_params (dept_id, code, type_pb) VALUES (?, ?, ?)
            ON CONFLICT (dept_id, code) DO UPDATE SET type_pb = EXCLUDED.type_pb
            """, DEPT, MP_RESPIRATORY_RATE, ProtoUtils.encodeValueMeta(
                ValueMetaTestUtils.newValueMetaFloat(1, false)));
        saveReading(MP_RESPIRATORY_RATE, start,
            GenericValuePB.newBuilder().setFloatVal(16).build(), "16");
        saveReading(MP_RESPIRATORY_RATE, start.plusHours(1),
            GenericValuePB.newBuilder().setStrVal("18").build(), "018");
        saveReading(MP_RESPIRATORY_RATE, start.plusHours(2),
            GenericValuePB.newBuilder().setStrVal("20").build(), "");
        saveReading(MP_RESPIRATORY_RATE, start.plusHours(3),
            GenericValuePB.newBuilder().setFloatVal(22).build(), "22");
        saveReading(MP_RESPIRATORY_RATE, end,
            GenericValuePB.newBuilder().setFloatVal(24).build(), "24");
        // 班末整点属于下一监测日，安徽二院需补读该条实记。
        Pair<ReturnCode, List<PatientSnapshotPB>> cached = snapshots.get(pid, List.of(DAY), false);
        assertThat(cached.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(cached.getSecond().getFirst().getObservation().getRecordCount()).isEqualTo(4);
        // 测试直接插入不触发失效。若重读窗口内实记，会多出 23。
        saveReading(MP_RESPIRATORY_RATE, start.plusHours(4),
            GenericValuePB.newBuilder().setFloatVal(23).build(), "23");
        try (PDDocument document = new PDDocument(); InputStream font = resources
            .getResource(properties.getAh2().getFont()).getInputStream()) {
            PDType0Font pdfFont = PDType0Font.load(document, font);
            assertThat(print(anhui, pdfFont))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_RESPIRATORY_RATE))
                .flatExtracting(row -> row.wrappedLinesByParam.get(AH2P_RESPIRATORY_RATE))
                .containsExactly("18", "20", "22", "24");
            // 休宁优先使用实记原文，仅在缺失时按值和字典格式化。
            String code = XiuningAh2ReportData.XN_RESPIRATORY_RATE;
            assertThat(print(xiuning, pdfFont))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(code))
                .flatExtracting(row -> row.wrappedLinesByParam.get(code))
                .containsExactly("16", "018", "20", "22");
        }
    }

    @Test
    void bothTemplatesReadRawNursingScoresAcrossMonitoringDayBoundary() throws IOException {
        LocalDateTime minute = start.plusHours(1);
        LocalDateTime earlier = minute.plusSeconds(4).plusNanos(456_000);
        LocalDateTime later = minute.plusSeconds(4).plusNanos(789_000);
        saveScore(start, "11分");
        saveScore(later, "13分");
        saveScore(earlier, "12分");
        saveScore(minute.plusHours(1), "");
        saveScore(end, "14分");
        Pair<ReturnCode, List<PatientSnapshotPB>> cached =
            snapshots.get(pid, List.of(DAY, DAY.plusDays(1)), false);
        assertThat(cached.getFirst().getCode()).isZero();
        assertThat(cached.getSecond().getFirst().getScoreRecordFactsCount()).isEqualTo(4);
        // 绕过业务失效，验证当日与次日班末整点都来自已生成的快照。
        jdbc.update("UPDATE patient_scores SET score_str = '99分' WHERE pid = ?", pid);
        try (PDDocument document = new PDDocument(); InputStream font = resources
            .getResource(properties.getAh2().getFont()).getInputStream()) {
            PDType0Font pdfFont = PDType0Font.load(document, font);
            List<Ah2PageData.RowBlock> rows = scoreRows(anhui, pdfFont);
            assertThat(rows).extracting(row -> row.timestamp).containsExactly(earlier, later, end);
            assertThat(rows).flatExtracting(row -> row.wrappedLinesByParam.get(AH2P_BRADEN))
                .containsExactly("12", "13", "14");
            List<Ah2PageData.RowBlock> merged = scoreRows(xiuning, pdfFont);
            assertThat(merged).extracting(row -> row.timestamp).containsExactly(start, minute);
            assertThat(merged).flatExtracting(row -> row.wrappedLinesByParam.get(AH2P_BRADEN))
                .containsExactly("11", "13");
        }
    }

    private List<Ah2PageData.RowBlock> scoreRows(Ah2ReportDataProvider provider, PDType0Font font) {
        return print(provider, font).stream()
            .filter(row -> row.wrappedLinesByParam.containsKey(AH2P_BRADEN)).toList();
    }

    private void saveScore(LocalDateTime time, String text) {
        // 旧 PB 中的编码、文本均与实记列不同，护理单按原始列打印。
        String pb = ProtoUtils.encodeScoreGroupPB(ScoreGroupPB.newBuilder().setPid(pid)
            .setCode("old-code").setGroupScoreText("旧文本").build());
        jdbc.update("""
            INSERT INTO patient_scores (pid, score_group_code, score, score_str, effective_time,
                modified_at, is_deleted) VALUES (?, ?, ?, ?, ?, ?, false)
            """, pid, PS_BRADEN, pb, text, time, time);
    }

    private void saveReading(String code, LocalDateTime time, GenericValuePB value, String text) {
        String encoded = ProtoUtils.encodeMonitoringValue(
            MonitoringValuePB.newBuilder().setValue(value).build());
        jdbc.update("""
            INSERT INTO patient_monitoring_records (pid, dept_id, monitoring_param_code,
                effective_time, modified_at, param_value, param_value_str, source, is_deleted)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'manual', false)
            """, pid, DEPT, code, time, time, encoded, text);
    }

    @Test
    void bothTemplatesSelectOneWholePrintableRecordPerMinute() throws IOException {
        LocalDateTime minute = start.plusHours(1);
        // 动脉优先，手工清空的乳酸不能被同一时刻项目更多的静脉血补回。
        long arterial = ph(minute, 1, "7.2");
        detail(arterial, BGA_LAC, "", "0");
        jdbc.update("UPDATE patient_bga_record_details SET is_deleted = true "
            + "WHERE record_id = ? AND monitoring_param_code = ?", arterial, BGA_LAC);
        long venous = ph(minute, 2, "7.6");
        detail(venous, BGA_LAC, encoded(1.2f), "1.2");
        saveReading(MP_BLOOD_GLUCOSE, minute, GenericValuePB.newBuilder().setFloatVal(6).build(),
            "6");

        // 同类别历史冲突。较早报告有两项，包括有效零。较晚报告含非有限和模板外项。
        LocalDateTime conflict = minute.plusMinutes(1);
        long earlier = ph(conflict.plusSeconds(3), 1, "7.3");
        detail(earlier, BGA_LAC, "", "0.00");
        long later = ph(conflict.plusSeconds(47), 1, "7.5");
        detail(later, BGA_PO2, encoded(Float.POSITIVE_INFINITY), "异常");
        detail(later, BGA_PCO2, encoded(30), "30");

        // 无可打印动脉项，其他类别同一时刻且项数相同，选主记录 ID 较大者。
        LocalDateTime fallback = minute.plusMinutes(2);
        long invalid = record(fallback, 1);
        detail(invalid, BGA_PH, ProtoUtils.encodeGenericValue(GenericValuePB.newBuilder()
            .setStrVal("7.43").build()), "7.43");
        detail(invalid, BGA_PO2, encoded(Float.NaN), "异常");
        ph(fallback, 2, "7.1");
        ph(fallback, 3, "7.4");
        // 同类别同分钟，第一份仅有 pH，不能把第二份的乳酸拼过去。
        LocalDateTime sparse = minute.plusMinutes(3);
        ph(sparse.plusSeconds(3), 1, "7.3");
        long complete = ph(sparse.plusSeconds(47), 1, "7.5");
        detail(complete, BGA_LAC, encoded(2.1f), "2.1");

        try (PDDocument document = new PDDocument(); InputStream font = resources
            .getResource(properties.getAh2().getFont()).getInputStream()) {
            PDType0Font pdfFont = PDType0Font.load(document, font);
            for (Ah2ReportDataProvider provider : List.of(anhui, xiuning)) {
                assertThat(print(provider, pdfFont)).as(provider.variant())
                    .filteredOn(row -> !row.isSummaryRow && !row.timestamp.isBefore(minute)
                        && row.timestamp.isBefore(sparse.plusMinutes(1)))
                    .extracting(row -> new Printed(row.timestamp.withSecond(0),
                        cell(row, AH2P_BGA_PH), cell(row, AH2P_BGA_LAC), cell(row, AH2P_BGA_PO2),
                        cell(row, AH2P_BLOOD_GLUCOSE)))
                    .containsExactly(
                        new Printed(minute, 7.2, null, null, 6.0),
                        new Printed(conflict, 7.3, 0.0, null, null),
                        new Printed(fallback, 7.4, null, null, null),
                        new Printed(sparse, 7.5, 2.1, null, null));
            }
        }
        // 评分仍取全部有效动脉原值。字典类型不匹配的历史值不应成为假零。
        assertThat(doctorPh(start, end)).extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("7.2", "7.3", "7.5", "7.3", "7.5");
        assertThat(reader.fetchArterialBgaRecords(pid, DEPT, Bga.PH, start, end).getSecond())
            .extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("7.2", "7.3", "7.5", "7.3", "7.5");
    }

    @Test
    void repeatAnhuiPrintsKeepOneBloodGasSourceAndReuseTheClinicalSnapshot() throws IOException {
        LocalDateTime minute = start.plusHours(1);
        ph(minute, 1, "7.2");
        long venous = ph(minute, 2, "7.6");
        detail(venous, BGA_LAC, encoded(1.2f), "1.2");
        try (PDDocument document = new PDDocument(); InputStream font = resources
            .getResource(properties.getAh2().getFont()).getInputStream()) {
            PDType0Font pdfFont = PDType0Font.load(document, font);
            String versionQuery =
                "SELECT xmin::text FROM patient_snapshots WHERE pid = ? AND statistics_date = ?";
            String version = null;
            for (int pass = 0; pass < 2; pass++) {
                assertThat(print(anhui, pdfFont)).filteredOn(row -> minute.equals(row.timestamp))
                    .singleElement().satisfies(row -> {
                        assertThat(cell(row, AH2P_BGA_PH)).isEqualTo(7.2);
                        assertThat(cell(row, AH2P_BGA_LAC)).isNull();
                    });
                String current = jdbc.queryForObject(versionQuery, String.class, pid, DAY);
                if (pass == 0) version = current;
                else assertThat(current).isEqualTo(version);
            }
        }
    }

    private record Printed(
        LocalDateTime minute, Double ph, Double lac, Double po2, Double glucose
    ) {}

    private Double cell(Ah2PageData.RowBlock row, String column) {
        List<String> values = row.wrappedLinesByParam.get(column);
        return values == null ? null : Double.valueOf(values.getFirst());
    }

    private String encoded(float value) {
        GenericValuePB result = GenericValuePB.newBuilder().setFloatVal(value).build();
        return ProtoUtils.encodeGenericValue(result);
    }

    private List<PatientBgaRecordPB> assertSnapshot(long boundary) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result =
            snapshots.get(pid, List.of(DAY, DAY.plusDays(1)), false);
        assertThat(result.getFirst().getCode()).as("%s", result.getFirst().getMsg()).isZero();
        List<PatientBgaRecordPB> day = result.getSecond().getFirst().getBgaRecordsList();
        assertThat(result.getSecond().getLast().getBgaRecordsList())
            .extracting(PatientBgaRecordPB::getId).containsExactly(boundary);

        List<PatientBgaRecord> source = reader.pageRecords(pid, start, end.minusNanos(1000))
            .stream().sorted(Comparator.comparing(PatientBgaRecord::getEffectiveTime)
                .thenComparing(PatientBgaRecord::getId)).toList();
        Map<Long, List<PatientBgaRecordDetail>> grouped = reader.detailsByRecord(source);
        assertThat(day).hasSize(5).zipSatisfy(source, (snapshot, row) -> {
            assertThat(snapshot.getId()).isEqualTo(row.getId());
            assertThat(snapshot.getBgaCategoryId()).isEqualTo(row.getBgaCategoryId());
            assertThat(snapshot.getEffectiveTimeIso8601())
                .isEqualTo(TimeUtils.toIso8601String(row.getEffectiveTime(), "UTC"));
            assertThat(snapshot.getEffectiveTimeUtcIso8601())
                .isEqualTo(TimeUtils.toIso8601StringWithNanos(row.getEffectiveTime(), "UTC"));
            List<PatientBgaRecordDetail> details = grouped.get(row.getId());
            assertThat(snapshot.getBgaResultList()).zipSatisfy(details, (value, detail) -> {
                assertThat(value.getId()).isEqualTo(detail.getId());
                assertThat(value.getParamCode()).isEqualTo(detail.getMonitoringParamCode());
                assertThat(value.getValueStr()).isEqualTo(detail.getParamValueStr());
                GenericValuePB original = ProtoUtils.decodeGenericValue(detail.getParamValue());
                assertThat(value.hasValue() ? value.getValue() : null).isEqualTo(original);
            });
        });
        assertThat(day.getFirst().getRecordedBy()).isEqualTo("录入姓名");
        assertThat(day.getFirst().getReviewedBy()).isEqualTo("审核姓名");
        assertThat(day.getFirst().getReviewedAtIso8601()).isEqualTo(
            TimeUtils.toIso8601StringWithNanos(source.getFirst().getReviewedAt(), "UTC"));
        assertThat(day.get(1).getBgaResult(0).hasValue()).isTrue();
        assertThat(day.get(1).getBgaResult(1).hasValue()).isFalse();
        return day;
    }

    private void assertCompact(List<PatientBgaRecordPB> day) {
        JfkDataSourcePB input = JfkDataSourcePB.newBuilder()
            .addInputData(JfkFieldDataPB.newBuilder().setId("pid")
                .setVal(JfkValPB.newBuilder().setInt64Val(pid)))
            .addInputData(JfkFieldDataPB.newBuilder().setId("query_start")
                .setVal(JfkValPB.newBuilder().setStrVal(TimeUtils.toIso8601String(start, "UTC"))))
            .build();
        StatsDayWindow window = resolver.resolve(TimeUtils.getDayMidnightUtc(
            DAY, ZoneId.of(config.getZoneId())), DEPT);
        CompactReportDay reportDay = new CompactReportDay(
            pid, DEPT, window, reportReader.readDay(pid, DEPT, window));
        Pair<ReturnCode, JfkDataSourcePB> result =
            compact.handleWithSnapshot(input, reportDay, false);
        assertThat(compact.handle(input).getSecond().getOutputData(0).getValsCount())
            .isEqualTo(day.size() + 1);
        assertThat(result.getFirst().getCode()).as("%s", result.getFirst().getMsg()).isZero();
        Map<String, List<JfkValPB>> columns = result.getSecond().getOutputDataList().stream()
            .collect(Collectors.toMap(JfkFieldDataPB::getId, JfkFieldDataPB::getValsList));
        // 录入人账号有签名图，审核人回退到保存的姓名。紧凑表优先保留原文。
        assertThat(columns.get("recorded_by").getFirst().getStrVal()).isEqualTo(SIGNATURE);
        assertThat(columns.get("reviewed_by").getFirst().getStrVal())
            .isEqualTo(day.getFirst().getReviewedBy());
        assertThat(columns.get("bga_details")).zipSatisfy(day, (cell, row) -> {
            String text = String.join("", cell.getStrsValList());
            for (BgaResultPB detail : row.getBgaResultList()) {
                assertThat(text).contains(detail.getValueStr());
            }
        });
    }

    private List<TimedGenericValuePB> doctorPh(LocalDateTime from, LocalDateTime to) {
        return factors.details("ApacheII", patients.findById(pid).orElseThrow(), "ph",
            TimeUtils.toIso8601StringWithNanos(from, "UTC"),
            TimeUtils.toIso8601StringWithNanos(to, "UTC")).getOrigValueList();
    }

    private void assertArterialHistory(LocalDateTime earlier, LocalDateTime later) {
        // 只取动脉有效值。展示到同一分钟，但秒级评分起点仍可以隔开两条历史血气。
        List<TimedGenericValuePB> values =
            reader.fetchArterialBgaRecords(pid, DEPT, Bga.PH, start, end).getSecond();
        assertThat(values).extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("07.100", "07.300", "07.500");
        assertThat(values.get(1).getRecordedAtIso8601())
            .isEqualTo(values.get(2).getRecordedAtIso8601());
        assertThat(doctorPh(start, end)).extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("07.100", "07.300", "07.500");
        assertThat(doctorPh(earlier, later)).extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("07.300");
        assertThat(reader.fetchArterialBgaRecords(pid, DEPT, Bga.PH, earlier, later)
            .getSecond()).containsExactly(values.get(1));
    }

    private List<Ah2PageData.RowBlock> print(
        Ah2ReportDataProvider provider, PDType0Font font
    ) {
        Ah2PdfContext ctx = new Ah2PdfContext();
        ctx.font = font;
        ctx.tblCommon = TableCommonPB.newBuilder().setWidth(900).setBodyRows(40).build();
        ctx.tblTxtStyle = TextStylePB.newBuilder().setFontSize(8).build();
        ParamColMetaPB column = ParamColMetaPB.newBuilder().setWidth(50).build();
        ctx.colMetaMap = Map.of(AH2P_BGA_LAC, column, AH2P_BGA_PH, column, AH2P_BGA_PO2, column,
            AH2P_BLOOD_GLUCOSE, column, AH2P_RESPIRATORY_RATE, column,
            XiuningAh2ReportData.XN_RESPIRATORY_RATE, column, AH2P_BRADEN, column);
        Pair<ReturnCode, List<Ah2PageData>> result = provider.collectPageData(
            ctx, pid, DEPT, start, end, "1");
        assertThat(result.getFirst().getCode()).as("%s", result.getFirst().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        return result.getSecond().stream()
            .flatMap(page -> page.rowBlocks.stream()).toList();
    }

    private void assertPrinted(
        Ah2ReportDataProvider provider, PDType0Font font,
        List<LocalDateTime> times, List<Double> values
    ) {
        List<Ah2PageData.RowBlock> rows = print(provider, font);
        assertThat(rows).as(provider.variant())
            .filteredOn(row -> start.plusMinutes(1).equals(row.timestamp))
            .singleElement().satisfies(row -> {
                assertThat(row.wrappedLinesByParam).doesNotContainKeys(AH2P_BGA_PH, AH2P_BGA_PO2);
                assertThat(row.wrappedLinesByParam.get(AH2P_BGA_LAC)).singleElement()
                    .satisfies(value -> assertThat(Double.parseDouble(value)).isZero());
            });
        List<Ah2PageData.RowBlock> phRows = rows.stream()
            .filter(row -> row.wrappedLinesByParam.containsKey(AH2P_BGA_PH)).toList();
        assertThat(phRows).as(provider.variant()).extracting(row -> row.timestamp)
            .containsExactlyElementsOf(times);
        assertThat(phRows).as(provider.variant())
            .extracting(row -> Double.parseDouble(row.wrappedLinesByParam.get(AH2P_BGA_PH)
                .getFirst())).containsExactlyElementsOf(values);
    }

    private long ph(LocalDateTime time, int category, String original) {
        long id = record(time, category);
        GenericValuePB value = GenericValuePB.newBuilder()
            .setFloatVal(Float.parseFloat(original)).build();
        detail(id, BGA_PH, ProtoUtils.encodeGenericValue(value), original);
        return id;
    }

    private long record(LocalDateTime time, int category) {
        return jdbc.queryForObject("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at,
                 from_monitoring, is_deleted)
            VALUES (?, ?, ?, ?, ?, false, false) RETURNING id
            """, Long.class, pid, DEPT, category, time, time);
    }

    private void detail(long id, String code, String encoded, String original) {
        jdbc.update("""
            INSERT INTO patient_bga_record_details
                (record_id, monitoring_param_code, param_value, param_value_str,
                 modified_at, is_deleted)
            VALUES (?, ?, ?, ?, ?, false)
            """, id, code, encoded, original, start);
    }

    private void sign(long id, LocalDateTime reviewedAt) {
        long account = jdbc.queryForObject("""
            INSERT INTO accounts (account_id, name, sign_pic, is_deleted)
            VALUES (?, '当前姓名', ?, false) RETURNING id
            """, Long.class, DEPT, SIGNATURE);
        jdbc.update("""
            UPDATE patient_bga_records SET recorded_by = ?, recorded_by_account_name = '录入姓名',
                recorded_at = ?, reviewed_by = 'legacy', reviewed_by_account_name = '审核姓名',
                reviewed_at = ? WHERE id = ?
            """, Long.toString(account), start, reviewedAt, id);
    }

    private long seedPatient(LocalDateTime start) {
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        locks.execute(List.of(LockKeys.deptMonitoringGroup(DEPT)), () -> {
            monitoring.initDept(DEPT);
            return null;
        });
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, half_day_shift_hours,
                 effective_time, modified_at, is_deleted)
            VALUES (?, 8, 8, 12, ?, ?, FALSE)
            """, DEPT, start.minusHours(8), start);
        return jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time, admission_status)
            VALUES (?, ?, ?) RETURNING id
            """, Long.class, DEPT, start, PatientEnums.ADMISSION_STATUS_ADMITTED);
    }

    private static final String DEPT = "bga-zero-templates";
    private static final LocalDate DAY = LocalDate.of(2025, 8, 1);
    private static final String SIGNATURE = "data:image/png;base64,"
        + "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lE"
        + "QVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII=";
    private final List<String> inserted = new ArrayList<>();
    private long pid;
    private LocalDateTime start;
    private LocalDateTime end;
    @Autowired private BgaReader reader;
    @Autowired private NursingReportReader reportReader;
    @Autowired private StatsDayWindowResolver resolver;
    @Autowired private DoctorFactorService factors;
    @Autowired private PatientReader patients;
    @Autowired private SnapshotService snapshots;
    @Autowired private PatientBgaRecordsDataSourceHandler compact;
    @Autowired private Config config;
    @Autowired private ReportProperties properties;
    @Autowired private ResourceLoader resources;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    @Autowired private DeptMonMetaService monitoring;
    @Autowired private AnhuiSecondHospitalAh2ReportData anhui;
    @Autowired private XiuningAh2ReportData xiuning;
}
