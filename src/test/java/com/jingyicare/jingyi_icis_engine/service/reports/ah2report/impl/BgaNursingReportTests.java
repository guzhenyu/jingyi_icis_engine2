package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import static com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkFieldDataPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.ParamColMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TableCommonPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TextStylePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.ApacheIIScorer;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PageData;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PdfContext;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportDataProvider;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.*;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaNursingReportTests extends TestsBase {
    @Test
    void reconcileMonitoringDayWithBothTemplatesCompactReportAndApache() throws IOException {
        start = TimeUtils.getUtcFromLocalDateTime(DAY.atTime(8, 0), config.getZoneId());
        end = TimeUtils.getUtcFromLocalDateTime(DAY.plusDays(1).atTime(8, 0), config.getZoneId());
        pid = seedPatient(start);
        LocalDateTime minute = start.plusHours(1);
        LocalDateTime earlier = minute.plusSeconds(3);
        LocalDateTime later = minute.plusSeconds(47);
        List<String> inserted = new ArrayList<>();
        try (PDDocument document = new PDDocument(); InputStream font = resources
            .getResource(properties.getAh2().getFont()).getInputStream()) {
            for (String code : List.of(BGA_LAC, BGA_PH, BGA_PO2)) {
                int count = jdbc.update("""
                    INSERT INTO monitoring_params
                        (code, name, type_pb, balance_type, display_order)
                    VALUES (?, '血气', ?, 0, 9999) ON CONFLICT (code) DO NOTHING
                    """, code, ProtoUtils.encodeValueMeta(
                        ValueMetaTestUtils.newValueMetaFloat(1, false)));
                if (count == 1) inserted.add(code);
            }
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
            assertCompact(day);
            assertApache(earlier, later);
            PDType0Font pdfFont = PDType0Font.load(document, font);
            // 安徽二院按 [班首 + 1 分钟, 班末] 读取，休宁按 [班首, 班末) 读取后按分钟分行。
            assertPrinted(anhui, pdfFont, List.of(earlier, later, start.plusHours(2), end),
                List.of(7.3, 7.5, 7.6, 7.4));
            assertPrinted(xiuning, pdfFont, List.of(start, minute, minute, start.plusHours(2)),
                List.of(7.1, 7.3, 7.5, 7.6));
            assertThat(jdbc.queryForObject("""
                SELECT recorded_by IS NULL AND recorded_at IS NULL
                FROM patient_bga_records WHERE id = ?
                """, Boolean.class, damaged)).isTrue();
        } finally {
            jdbc.update("""
                DELETE FROM patient_bga_record_details WHERE record_id IN
                    (SELECT id FROM patient_bga_records WHERE pid = ?)
                """, pid);
            jdbc.update("DELETE FROM patient_bga_records WHERE pid = ?", pid);
            jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
            jdbc.update("DELETE FROM accounts WHERE account_id = ?", DEPT);
            jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
            jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
            jdbc.update("""
                DELETE FROM dept_monitoring_group_params WHERE dept_monitoring_group_id IN
                    (SELECT id FROM dept_monitoring_groups WHERE dept_id = ?)
                """, DEPT);
            jdbc.update("DELETE FROM dept_monitoring_groups WHERE dept_id = ?", DEPT);
            jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
            jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?)",
                LockKeys.deptMonitoringGroup(DEPT), LockKeys.patientSnapshot(pid),
                LockKeys.medicationOrderGroup(pid));
            for (String code : inserted) {
                jdbc.update("DELETE FROM monitoring_params WHERE code = ?", code);
            }
        }
    }

    private List<PatientBgaRecordPB> assertSnapshot(long boundary) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result =
            snapshots.get(pid, List.of(DAY, DAY.plusDays(1)), false);
        assertThat(result.getFirst().getCode()).as("%s", result.getFirst().getMsg()).isZero();
        List<PatientBgaRecordPB> day = result.getSecond().getFirst().getBgaRecordsList();
        assertThat(result.getSecond().getLast().getBgaRecordsList())
            .extracting(PatientBgaRecordPB::getId).containsExactly(boundary);

        BgaReader.Report source = reader.readReport(pid, start, end);
        assertThat(day).hasSize(5).zipSatisfy(source.records(), (snapshot, row) -> {
            assertThat(snapshot.getId()).isEqualTo(row.getId());
            assertThat(snapshot.getBgaCategoryId()).isEqualTo(row.getBgaCategoryId());
            assertThat(snapshot.getEffectiveTimeIso8601())
                .isEqualTo(TimeUtils.toIso8601String(row.getEffectiveTime(), "UTC"));
            List<PatientBgaRecordDetail> details = source.detailsByRecord().get(row.getId());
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
            TimeUtils.toIso8601StringWithNanos(source.records().getFirst().getReviewedAt(), "UTC"));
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
        Pair<ReturnCode, JfkDataSourcePB> result = compact.handle(input);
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

    private void assertApache(LocalDateTime earlier, LocalDateTime later) {
        // 只取动脉有效值。展示到同一分钟，但秒级评分起点仍可以隔开两条历史血气。
        Pair<ReturnCode, DiseaseItemDetailsPB> all =
            apache.getApacheFactorDetails(pid, DEPT, "ph", start, end);
        assertThat(all.getFirst().getCode()).isZero();
        List<TimedGenericValuePB> values = all.getSecond().getOrigValueList();
        assertThat(values).extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("07.100", "07.300", "07.500");
        assertThat(values.get(1).getRecordedAtIso8601())
            .isEqualTo(values.get(2).getRecordedAtIso8601());
        assertThat(apache.getApacheFactorDetails(pid, DEPT, "ph", earlier, later)
            .getSecond().getOrigValueList()).containsExactly(values.get(1));
    }

    private void assertPrinted(
        Ah2ReportDataProvider provider, PDType0Font font,
        List<LocalDateTime> times, List<Double> values
    ) {
        Ah2PdfContext ctx = new Ah2PdfContext();
        ctx.font = font;
        ctx.tblCommon = TableCommonPB.newBuilder().setWidth(900).setBodyRows(40).build();
        ctx.tblTxtStyle = TextStylePB.newBuilder().setFontSize(8).build();
        ParamColMetaPB column = ParamColMetaPB.newBuilder().setWidth(50).build();
        ctx.colMetaMap = Map.of(AH2P_BGA_LAC, column, AH2P_BGA_PH, column, AH2P_BGA_PO2, column);
        Pair<ReturnCode, List<Ah2PageData>> result = provider.collectPageData(
            ctx, pid, DEPT, start, end, "1");
        assertThat(result.getFirst().getCode()).as("%s", result.getFirst().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        List<Ah2PageData.RowBlock> rows = result.getSecond().stream()
            .flatMap(page -> page.rowBlocks.stream()).toList();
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
    private long pid;
    private LocalDateTime start;
    private LocalDateTime end;
    @Autowired private BgaReader reader;
    @Autowired private ApacheIIScorer apache;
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
