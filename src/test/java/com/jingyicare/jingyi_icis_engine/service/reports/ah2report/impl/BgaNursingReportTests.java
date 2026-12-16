package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import static com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.ParamColMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TableCommonPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TextStylePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PageData;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PdfContext;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportDataProvider;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaNursingReportTests extends TestsBase {
    @Test
    void bothTemplatesPrintZeroAndLeaveMissingOrDamagedValuesBlank() throws IOException {
        LocalDateTime start = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2025, 8, 1, 8, 0), config.getZoneId());
        long pid = seedPatient(start);
        LocalDateTime time = start.plusHours(1);
        long id = jdbc.queryForObject("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at,
                 from_monitoring, is_deleted)
            VALUES (?, ?, 1, ?, ?, FALSE, FALSE) RETURNING id
            """, Long.class, pid, DEPT, time, time);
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
            String zero = ProtoUtils.encodeGenericValue(
                GenericValuePB.newBuilder().setFloatVal(0).build());
            assertThat(zero).isEmpty();
            jdbc.update("""
                INSERT INTO patient_bga_record_details
                    (record_id, monitoring_param_code, param_value, param_value_str,
                     modified_at, is_deleted)
                VALUES (?, ?, ?, '0.00', ?, FALSE), (?, ?, '!', '0', ?, FALSE)
                """, id, BGA_LAC, zero, time, id, BGA_PH, time);
            PDType0Font pdfFont = PDType0Font.load(document, font);
            assertPrinted(anhui, pid, start, time, pdfFont);
            assertPrinted(xiuning, pid, start, time, pdfFont);
            assertThat(jdbc.queryForObject("""
                SELECT recorded_by IS NULL AND recorded_at IS NULL
                FROM patient_bga_records WHERE id = ?
                """, Boolean.class, id)).isTrue();
        } finally {
            jdbc.update("DELETE FROM patient_bga_record_details WHERE record_id = ?", id);
            jdbc.update("DELETE FROM patient_bga_records WHERE id = ?", id);
            for (String code : inserted) {
                jdbc.update("DELETE FROM monitoring_params WHERE code = ?", code);
            }
        }
    }

    private void assertPrinted(
        Ah2ReportDataProvider provider, long pid, LocalDateTime start,
        LocalDateTime time, PDType0Font font
    ) {
        Ah2PdfContext ctx = new Ah2PdfContext();
        ctx.font = font;
        ctx.tblCommon = TableCommonPB.newBuilder().setWidth(900).setBodyRows(40).build();
        ctx.tblTxtStyle = TextStylePB.newBuilder().setFontSize(8).build();
        ParamColMetaPB column = ParamColMetaPB.newBuilder().setWidth(50).build();
        ctx.colMetaMap = Map.of(AH2P_BGA_LAC, column, AH2P_BGA_PH, column, AH2P_BGA_PO2, column);
        Pair<ReturnCode, List<Ah2PageData>> result = provider.collectPageData(
            ctx, pid, DEPT, start, start.plusHours(2), "1");
        assertThat(result.getFirst().getCode()).as("%s", result.getFirst().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        List<Ah2PageData.RowBlock> rows = result.getSecond().stream()
            .flatMap(page -> page.rowBlocks.stream()).filter(row -> time.equals(row.timestamp))
            .toList();
        assertThat(rows).as(provider.variant()).singleElement().satisfies(row -> {
            assertThat(row.wrappedLinesByParam).doesNotContainKeys(AH2P_BGA_PH, AH2P_BGA_PO2);
            assertThat(row.wrappedLinesByParam.get(AH2P_BGA_LAC)).singleElement()
                .satisfies(value -> assertThat(Double.parseDouble(value)).isZero());
        });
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
    @Autowired private Config config;
    @Autowired private ReportProperties properties;
    @Autowired private ResourceLoader resources;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    @Autowired private DeptMonMetaService monitoring;
    @Autowired private AnhuiSecondHospitalAh2ReportData anhui;
    @Autowired private XiuningAh2ReportData xiuning;
}
