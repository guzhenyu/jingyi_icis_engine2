package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ResourceLoader;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.ParamColMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TableCommonPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TextStylePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PageData;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PdfContext;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class XiuningAh2ReportDataTests extends TestsBase {
    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 10})
    void historicalCutoffsUseExactStatsAndKeepDetailRowsContinuous(int cutpoint)
        throws IOException {
        String deptId = "xiuning-stats-cutover-" + cutpoint;
        long patientId = seedPatient(deptId, cutpoint);
        LocalDateTime previousStart = at(DAY.minusDays(1), 8);
        LocalDateTime previousEnd = at(DAY, 8);
        LocalDateTime queryEnd = at(DAY, 18);
        recordValue(patientId, deptId, FIXED_OUTPUT, 15, at(DAY.minusDays(1), 15));
        recordValue(patientId, deptId, FIXED_OUTPUT, 10, at(DAY, 6));
        recordValue(patientId, deptId, FIXED_OUTPUT, 20, at(DAY, 7));
        recordValue(patientId, deptId, FIXED_OUTPUT, 30, at(DAY, 9));
        recordValue(patientId, deptId, FIXED_OUTPUT, 40, at(DAY, 11));
        recordValue(patientId, deptId, FIXED_OUTPUT, 50, at(DAY, 19));
        for (int hour : List.of(7, 9, 11, 18)) {
            recordValue(patientId, deptId, "temperature", 37, at(DAY, hour));
        }

        List<Ah2PageData.RowBlock> rows = printRows(patientId, deptId, previousStart, queryEnd);

        assertThat(rows).extracting(row -> row.timestamp).isSorted();
        assertThat(rows).filteredOn(row ->
            row.wrappedLinesByParam.containsKey(XiuningAh2ReportData.XN_TEMPERATURE))
            .extracting(row -> row.timestamp).containsExactly(at(DAY, 7), at(DAY, 9), at(DAY, 11));
        LocalDateTime previousHalf = at(DAY.minusDays(1), 19);
        LocalDateTime currentHalf = at(DAY, cutpoint == 6 ? 7 : 17);
        assertSummary(rows, previousHalf, Consts.REPORT_TEMPLATE_AH2_HALF_DAY_SUMMARY, 15);
        assertSummary(rows, previousEnd, Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 45);
        assertSummary(rows, currentHalf,
            Consts.REPORT_TEMPLATE_AH2_HALF_DAY_SUMMARY, cutpoint == 6 ? 10 : 40);
        assertThat(rows).filteredOn(row -> row.isSummaryRow).extracting(row -> row.timestamp)
            .containsExactlyInAnyOrder(previousHalf, previousEnd, currentHalf);
        assertDailyOutput(patientId, DAY.minusDays(1), 45);
        float currentTotal = cutpoint == 6 ? 150 : 90;
        long currentDailyId = assertDailyOutput(patientId, DAY, currentTotal);
        long currentHourlyId = assertHourlyOutput(patientId, at(DAY, 19), 50);

        LocalDateTime newCurrentOutput = at(DAY, 20);
        recordValue(patientId, deptId, FIXED_OUTPUT, 5, at(DAY.minusDays(1), 16));
        recordValue(patientId, deptId, FIXED_OUTPUT, 7, newCurrentOutput);

        List<Ah2PageData.RowBlock> reprinted =
            printRows(patientId, deptId, previousStart, previousEnd);
        assertSummary(reprinted, previousEnd, Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 50);
        assertDailyOutput(patientId, DAY.minusDays(1), 50);
        assertThat(assertDailyOutput(patientId, DAY, currentTotal)).isEqualTo(currentDailyId);
        assertThat(assertHourlyOutput(patientId, at(DAY, 19), 50)).isEqualTo(currentHourlyId);
        assertThat(hourlyOutput(patientId, newCurrentOutput)).isEmpty();
    }

    @Test
    void shouldSkipFutureFixedTubeStatsTimes() {
        String zoneId = "Asia/Shanghai";
        LocalDateTime startUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2026, 7, 8, 7, 0), zoneId
        );
        LocalDateTime endUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2026, 7, 9, 7, 0), zoneId
        );
        LocalDateTime nowUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2026, 7, 8, 10, 30), zoneId
        );

        List<LocalDateTime> statsTimes = XiuningAh2ReportData.getFixedTubeStatsTimes(
            startUtc, endUtc, nowUtc, zoneId
        );

        assertEquals(
            List.of(TimeUtils.getUtcFromLocalDateTime(LocalDateTime.of(2026, 7, 8, 8, 0), zoneId)),
            statsTimes
        );
    }

    @Test
    void shouldClipLastPageDataEndToDischargeQueryEnd() {
        String zoneId = "Asia/Shanghai";
        LocalDateTime shiftEndUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2026, 7, 10, 7, 0), zoneId
        );
        LocalDateTime dischargeUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2026, 7, 9, 8, 24), zoneId
        );

        LocalDateTime dataEndUtc = XiuningAh2ReportData.resolvePageDataEnd(shiftEndUtc, dischargeUtc);

        assertEquals(dischargeUtc, dataEndUtc);
    }

    @Test
    void shouldOnlyAddFullDaySummaryAtNaturalShiftEnd() {
        String zoneId = "Asia/Shanghai";
        LocalDateTime shiftEndUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2026, 7, 14, 7, 0), zoneId
        );
        LocalDateTime nextShiftEndUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2026, 7, 15, 7, 0), zoneId
        );
        LocalDateTime clippedEndUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2026, 7, 14, 7, 59), zoneId
        );

        assertTrue(XiuningAh2ReportData.shouldAddFullDaySummary(shiftEndUtc, shiftEndUtc));
        assertFalse(XiuningAh2ReportData.shouldAddFullDaySummary(clippedEndUtc, nextShiftEndUtc));
    }

    @Test
    void shouldMoveExactBoundaryRowsToPreviousShiftAndMerge() {
        LocalDateTime previousStart = LocalDateTime.of(2026, 7, 9, 23, 0);
        LocalDateTime boundary = LocalDateTime.of(2026, 7, 10, 23, 0);
        LocalDateTime currentEnd = LocalDateTime.of(2026, 7, 11, 23, 0);

        Ah2PageData previous = pageData(
            previousStart, boundary,
            row(boundary, Map.of(XiuningAh2ReportData.XN_INTAKE_AMOUNT, List.of("100"))),
            summary(boundary, "总计")
        );
        Ah2PageData current = pageData(
            boundary, currentEnd,
            row(boundary, Map.of(XiuningAh2ReportData.XN_TEMPERATURE, List.of("37"))),
            row(boundary.plusMinutes(1), Map.of(XiuningAh2ReportData.XN_HR, List.of("80")))
        );

        XiuningAh2ReportData.moveBoundaryRowsToPreviousShift(new ArrayList<>(List.of(previous, current)));

        assertEquals(2, previous.rowBlocks.size());
        Ah2PageData.RowBlock merged = previous.rowBlocks.get(0);
        assertFalse(merged.isSummaryRow);
        assertEquals(boundary, merged.timestamp);
        assertEquals(List.of("100"), merged.wrappedLinesByParam.get(XiuningAh2ReportData.XN_INTAKE_AMOUNT));
        assertEquals(List.of("37"), merged.wrappedLinesByParam.get(XiuningAh2ReportData.XN_TEMPERATURE));
        assertTrue(previous.rowBlocks.get(1).isSummaryRow);

        assertEquals(1, current.rowBlocks.size());
        assertEquals(boundary.plusMinutes(1), current.rowBlocks.get(0).timestamp);
        assertEquals(List.of("80"), current.rowBlocks.get(0).wrappedLinesByParam.get(XiuningAh2ReportData.XN_HR));
    }

    private Ah2PageData pageData(
        LocalDateTime start, LocalDateTime end, Ah2PageData.RowBlock... rowBlocks
    ) {
        Ah2PageData pageData = new Ah2PageData();
        pageData.pageStartTs = start;
        pageData.pageEndTs = end;
        pageData.rowBlocks.addAll(List.of(rowBlocks));
        return pageData;
    }

    private Ah2PageData.RowBlock row(LocalDateTime timestamp, Map<String, List<String>> lines) {
        Ah2PageData.RowBlock rowBlock = new Ah2PageData.RowBlock();
        rowBlock.timestamp = timestamp;
        rowBlock.wrappedLinesByParam = new HashMap<>(lines);
        return rowBlock;
    }

    private Ah2PageData.RowBlock summary(LocalDateTime timestamp, String value) {
        Ah2PageData.RowBlock rowBlock = new Ah2PageData.RowBlock();
        rowBlock.timestamp = timestamp;
        rowBlock.isSummaryRow = true;
        rowBlock.summary = new ArrayList<>(List.of(value));
        return rowBlock;
    }

    private long seedPatient(String deptId, int cutpoint) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        departments.save(new RbacDepartment(deptId, deptId));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(deptId)), () -> {
            deptMonMetaService.initDept(deptId);
            return null;
        });
        shifts.saveAll(List.of(
            shift(deptId, DAY.minusDays(1), 8, 11),
            shift(deptId, DAY, cutpoint, cutpoint == 6 ? 1 : 7)));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            690L + cutpoint, PatientEnums.ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(at(DAY.minusDays(1), 8));
        patient.setDischargeTime(null);
        return patients.save(patient).getId();
    }

    private BalanceStatsShift shift(String deptId, LocalDate date, int hour, int halfDayHours) {
        LocalDateTime effectiveTime = at(date, 0);
        return BalanceStatsShift.builder().deptId(deptId).startHour(hour).monStartHour(8)
            .halfDayShiftHours(halfDayHours).effectiveTime(effectiveTime).isDeleted(false)
            .modifiedAt(effectiveTime).build();
    }

    private void recordValue(long pid, String deptId, String code, float value, LocalDateTime utc) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(deptId).setParamCode(code)
            .setRecordedAtIso8601(TimeUtils.toIso8601String(utc, "UTC"))
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        assertThat(webApi.addPatientMonitoringRecord(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private List<Ah2PageData.RowBlock> printRows(
        long patientId, String deptId, LocalDateTime start, LocalDateTime end
    ) throws IOException {
        try (PDDocument document = new PDDocument(); InputStream font = resources
            .getResource(reportProperties.getAh2().getFont()).getInputStream()) {
            Ah2PdfContext ctx = new Ah2PdfContext();
            ctx.font = PDType0Font.load(document, font);
            ctx.tblCommon = TableCommonPB.newBuilder().setWidth(900).setBodyRows(40).build();
            ctx.tblTxtStyle = TextStylePB.newBuilder().setFontSize(8).build();
            ctx.colMetaMap = Map.of(XiuningAh2ReportData.XN_TEMPERATURE,
                ParamColMetaPB.newBuilder().setWidth(50).build());
            Pair<ReturnCode, List<Ah2PageData>> result = reportData.collectPageData(
                ctx, patientId, deptId, start, end, "1");
            assertThat(result.getFirst().getCode()).as("%s", result.getFirst().getMsg())
                .isEqualTo(StatusCode.OK_VALUE);
            return result.getSecond().stream().flatMap(p -> p.rowBlocks.stream()).toList();
        }
    }

    private void assertSummary(
        List<Ah2PageData.RowBlock> rows, LocalDateTime timestamp, String title, int outputMl
    ) {
        assertThat(rows).filteredOn(row -> row.isSummaryRow && timestamp.equals(row.timestamp))
            .singleElement().satisfies(row -> assertThat(String.join("", row.summary))
                .startsWith(title).containsPattern("出量 " + outputMl + "(?:\\.0+)?ml"));
    }

    private long assertDailyOutput(long pid, LocalDate date, float expected) {
        PatientMonitoringRecordStatsDaily row = dailyStats
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(date, 0)).orElseThrow();
        assertThat(ProtoUtils.decodeGenericValue(row.getParamValue()).getFloatVal())
            .isEqualTo(expected);
        return row.getId();
    }

    private long assertHourlyOutput(long pid, LocalDateTime utc, float expected) {
        PatientMonitoringRecord row = hourlyOutput(pid, utc).orElseThrow();
        assertThat(ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue().getFloatVal())
            .isEqualTo(expected);
        return row.getId();
    }

    private Optional<PatientMonitoringRecord> hourlyOutput(long pid, LocalDateTime utc) {
        return records.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.NET_HOURLY_OUT_CODE, utc);
    }

    private LocalDateTime at(LocalDate date, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, 0), config.getZoneId());
    }

    private static final LocalDate DAY = LocalDate.of(2025, 1, 19);
    private static final String FIXED_OUTPUT = "test_param3_out";

    @Autowired private Config config;
    @Autowired private ReportProperties reportProperties;
    @Autowired private ResourceLoader resources;
    @Autowired private XiuningAh2ReportData reportData;
    @Autowired private WebApiService webApi;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
}
