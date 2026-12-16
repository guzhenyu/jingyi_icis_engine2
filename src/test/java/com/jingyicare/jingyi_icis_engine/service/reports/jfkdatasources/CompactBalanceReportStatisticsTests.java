package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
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
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddTubeTypeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddTubeTypeResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewPatientTubeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourceMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkElementMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkFieldMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkPageElementDataTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkPagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkTableColumnMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkTablePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportCommon.ReportMonGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportCompact.CompactReportTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.archives.ArchiveService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataService;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataSourceIds;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.compactreport.*;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkrenderer.JfkPdfRenderer;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientTubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.DrainageParamCode;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class CompactBalanceReportStatisticsTests extends TestsBase {
    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 10})
    void printingPreviousDayRecomputesItWithoutOverwritingCutoverDay(
        int cutoverHour, @TempDir Path temp
    ) throws IOException {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        PatientRecord patient = seedPatientWithCutover(cutoverHour);
        long pid = patient.getId();
        String tubeCode = insertTube(patient, at(CUTOVER_DAY, 10));
        LocalDateTime previousOutputTime = at(PREVIOUS_DAY, 9);
        LocalDateTime previousLast = at(CUTOVER_DAY, 7);
        LocalDateTime previousEnd = at(CUTOVER_DAY, 8);
        LocalDateTime cutoverStart = at(CUTOVER_DAY, cutoverHour);
        LocalDateTime cutoverTubeOutputTime = at(CUTOVER_DAY, 12);
        LocalDateTime cutoverLast = at(CUTOVER_DAY.plusDays(1), cutoverHour - 1);
        LocalDateTime cutoverEnd = at(CUTOVER_DAY.plusDays(1), cutoverHour);
        recordOutput(patient, FIXED_OUTPUT, 25, previousOutputTime);
        recordOutput(patient, FIXED_OUTPUT, 31, previousLast);
        recordOutput(patient, FIXED_OUTPUT, 40, previousEnd);
        recordOutput(patient, FIXED_OUTPUT, 22, cutoverStart);
        recordOutput(patient, FIXED_OUTPUT, 15, cutoverTubeOutputTime);
        recordOutput(patient, tubeCode, 80, cutoverTubeOutputTime);
        recordOutput(patient, FIXED_OUTPUT, 17, cutoverLast);
        recordOutput(patient, FIXED_OUTPUT, 149, cutoverEnd);

        boolean overlaps = cutoverHour == 6;
        int cutoverFixedTotal = overlaps ? 125 : 54;
        int previousTotal = overlaps ? 78 : 56;

        CompactReportService reports = compactReports(temp);
        Path cutoverPdf = temp.resolve("cutover.pdf");
        printDay(reports, patient, CUTOVER_DAY, cutoverPdf);
        assertThat(pdfText(cutoverPdf))
            .contains(TUBE_NAME, "80", Integer.toString(cutoverFixedTotal));
        assertThat(hourlyOutput(pid, previousOutputTime, cutoverStart)).isEmpty();
        assertThat(dailyOutput(pid, PREVIOUS_DAY)).isEmpty();

        List<Tuple> expectedCutover = new ArrayList<>(List.of(tuple(cutoverStart, 22f),
            tuple(cutoverTubeOutputTime, 95f), tuple(cutoverLast, 17f)));
        if (overlaps) {
            expectedCutover.addAll(List.of(tuple(previousLast, 31f), tuple(previousEnd, 40f)));
        }
        List<PatientMonitoringRecord> cutoverHours =
            hourlyOutput(pid, cutoverStart, cutoverEnd.plusHours(1));
        assertHourlyValues(cutoverHours, expectedCutover);
        PatientMonitoringRecordStatsDaily cutoverTotal =
            assertDailyOutput(pid, CUTOVER_DAY, cutoverFixedTotal + 80);

        Path previousPdf = temp.resolve("previous.pdf");
        printDay(reports, patient, PREVIOUS_DAY, previousPdf);
        assertThat(pdfText(previousPdf)).contains(Integer.toString(previousTotal))
            .doesNotContain(TUBE_NAME);
        List<Tuple> expectedPrevious = new ArrayList<>(List.of(tuple(previousOutputTime, 25f),
            tuple(previousLast, 31f)));
        if (overlaps) expectedPrevious.add(tuple(cutoverStart, 22f));
        assertHourlyValues(hourlyOutput(pid, at(PREVIOUS_DAY, 8), previousEnd), expectedPrevious);
        assertDailyOutput(pid, PREVIOUS_DAY, previousTotal);
        if (!overlaps) assertThat(hourlyOutput(pid, previousEnd, cutoverStart)).isEmpty();
        assertThat(hourlyOutput(pid, cutoverStart, cutoverEnd.plusHours(1)))
            .containsExactlyInAnyOrderElementsOf(cutoverHours);
        assertThat(assertDailyOutput(pid, CUTOVER_DAY, cutoverFixedTotal + 80))
            .isEqualTo(cutoverTotal);
    }

    private PatientRecord seedPatientWithCutover(int cutoverHour) {
        String deptId = DEPT_ID + "-" + cutoverHour;
        departments.save(new RbacDepartment(deptId, deptId));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(deptId)), () -> {
            deptMonMetaService.initDept(deptId);
            return null;
        });
        shifts.saveAll(List.of(shift(deptId, PREVIOUS_DAY, 8),
            shift(deptId, CUTOVER_DAY, cutoverHour)));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            cutoverHour == 6 ? 608L : 628L, PatientEnums.ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(at(PREVIOUS_DAY.minusDays(1), 0));
        patient.setDischargeTime(null);
        return patients.save(patient);
    }

    private BalanceStatsShift shift(String deptId, LocalDate day, int startHour) {
        LocalDateTime effectiveTime = at(day, 0);
        return BalanceStatsShift.builder().deptId(deptId)
            .startHour(startHour).monStartHour(8).halfDayShiftHours(12)
            .effectiveTime(effectiveTime).isDeleted(false).modifiedAt(effectiveTime).build();
    }

    private String insertTube(PatientRecord patient, LocalDateTime insertedAt) {
        String drainageType = config.getTube().getDrainageTubeType();
        AddTubeTypeReq typeRequest = AddTubeTypeReq.newBuilder()
            .setDepartmentId(patient.getDeptId())
            .setTubeType(TubeTypePB.newBuilder().setType(drainageType).setName(TUBE_NAME)
                .setDisplayOrder(1))
            .build();
        AddTubeTypeResp type = tubeService.addTubeType(ProtoUtils.protoToJson(typeRequest));
        assertThat(type.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        NewPatientTubeReq insert = NewPatientTubeReq.newBuilder().setPid(patient.getId())
            .setTubeTypeId(type.getAddedTubeTypeId()).setTubeName(TUBE_NAME)
            .setInsertedAtIso8601(TimeUtils.toIso8601String(insertedAt, "UTC"))
            .build();
        assertThat(patientTubeService.newPatientTube(ProtoUtils.protoToJson(insert))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return DrainageParamCode.getMonitoringParamCode(drainageType, TUBE_NAME);
    }

    private void recordOutput(PatientRecord patient, String code, float value, LocalDateTime utc) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(patient.getId()).setDeptId(patient.getDeptId()).setParamCode(code)
            .setRecordedAtIso8601(TimeUtils.toIso8601String(utc, "UTC"))
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        assertThat(patientMonitoringService
            .addPatientMonitoringRecord(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private CompactReportService compactReports(Path temp) throws IOException {
        JfkTablePB outflow = JfkTablePB.newBuilder().setId(TABLE_ID).setType("table")
            .setDataSourceMetaId(JfkDataSourceIds.PATIENT_BALANCE_RECORDS)
            .setX(20).setY(500).setRows(2).setCols(2).setFontSize(10)
            .addCellHeights(18).addCellHeights(18).addCellWidths(150).addCellWidths(60)
            .addColumnMetas(column("param_name")).addColumnMetas(column("acc_ml")).build();
        CompactReportTemplatePB template = CompactReportTemplatePB.newBuilder()
            .setTemplate(JfkTemplatePB.newBuilder().setName("出量单").setPageSizeId(2)
                .addPages(JfkPagePB.newBuilder().addTables(outflow)))
            .addBalanceGroup(ReportMonGroupPB.newBuilder().setTableId(TABLE_ID)
                .addParamCode(FIXED_OUTPUT)
                .addParamCode(reportProperties.getCompact().getPatientBalanceRecords()
                    .getDrainageTubeParams()))
            .build();
        Path templatePath = Files.writeString(temp.resolve("balance-template.pb.txt"),
            template.toString());
        ReportProperties properties = new ReportProperties();
        properties.getCompact().setTemplate(templatePath.toUri().toString());
        properties.getCompact().setFont(reportProperties.getCompact().getFont());
        CompactReportTemplateLoader loader = new CompactReportTemplateLoader(properties, resources);

        Config.Builder renderConfig = config.toBuilder();
        renderConfig.getJfkBuilder().addDataSources(JfkDataSourceMetaPB.newBuilder()
            .setId(JfkDataSourceIds.PATIENT_BALANCE_RECORDS)
            .addOutputFields(outputField("param_name")).addOutputFields(outputField("acc_ml")));
        ConfigProtoService proto = new ConfigProtoService(renderConfig.build(), null, null, null);
        ArchiveService archive = mock(ArchiveService.class);
        when(archive.buildRelativeUrl(anyLong(), anyInt(), any(), anyString()))
            .thenReturn("/archives/compact-test.pdf");
        return new CompactReportService(proto, properties, resources, loader, dataSourceBuilder,
            dataService, renderer, archive, signatures, settingsStore);
    }

    private JfkTableColumnMetaPB column(String fieldId) {
        return JfkTableColumnMetaPB.newBuilder().setId(fieldId)
            .setElementMeta(JfkElementMetaPB.newBuilder()
                .setContentType(JfkPageElementDataTypePB.JFK_DATA_SOURCE_VALUE)
                .setDataSourceFieldId(fieldId))
            .build();
    }

    private JfkFieldMetaPB outputField(String id) {
        return JfkFieldMetaPB.newBuilder().setId(id).setIsArray(true)
            .setValMeta(JfkValMetaPB.newBuilder().setValType(JfkValTypePB.STRINGS_VALUE)).build();
    }

    private void printDay(
        CompactReportService reports, PatientRecord patient, LocalDate day, Path output
    ) {
        MonitoringReportRequest request = MonitoringReportRequest.builder()
            .pid(patient.getId()).deptId(patient.getDeptId())
            .groupType(MonEnums.GROUP_TYPE_BALANCE).balanceReport(true)
            .shiftStartTime(day.atTime(8, 0)).queryStartUtc(at(day, 8))
            .queryEndUtc(at(day.plusDays(1), 8).minusMinutes(1)).reportPath(output.toString())
            .build();
        ReturnCode result = reports.generate(request);
        assertThat(result.getCode()).as("%s", result.getMsg()).isEqualTo(StatusCode.OK_VALUE);
    }

    private String pdfText(Path path) throws IOException {
        try (PDDocument pdf = Loader.loadPDF(path.toFile())) {
            return new PDFTextStripper().getText(pdf);
        }
    }

    private List<PatientMonitoringRecord> hourlyOutput(
        long pid, LocalDateTime start, LocalDateTime end
    ) {
        return records.findByPidAndParamCodeAndEffectiveTimeRange(
            pid, MonEnums.NET_HOURLY_OUT_CODE, start, end);
    }

    private void assertHourlyValues(List<PatientMonitoringRecord> rows, List<Tuple> expected) {
        assertThat(rows).extracting(PatientMonitoringRecord::getEffectiveTime,
            row -> ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue().getFloatVal())
            .containsExactlyInAnyOrderElementsOf(expected);
    }

    private List<PatientMonitoringRecordStatsDaily> dailyOutput(long pid, LocalDate day) {
        return dailyStats.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(day, 0)).stream().toList();
    }

    private PatientMonitoringRecordStatsDaily assertDailyOutput(
        long pid, LocalDate day, float value
    ) {
        List<PatientMonitoringRecordStatsDaily> rows = dailyOutput(pid, day);
        assertThat(rows).singleElement().satisfies(row -> assertThat(
            ProtoUtils.decodeGenericValue(row.getParamValue()).getFloatVal()).isEqualTo(value));
        return rows.getFirst();
    }

    private LocalDateTime at(LocalDate day, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(day.atTime(hour, 0), config.getZoneId());
    }

    private static final String DEPT_ID = "compact-balance-cutover-test";
    private static final String FIXED_OUTPUT = "test_param3_out";
    private static final String TUBE_NAME = "CutoverDrainage";
    private static final String TABLE_ID = "test-outflow";
    private static final LocalDate PREVIOUS_DAY = LocalDate.of(2025, 1, 18);
    private static final LocalDate CUTOVER_DAY = PREVIOUS_DAY.plusDays(1);

    @Autowired private Config config;
    @Autowired private ReportProperties reportProperties;
    @Autowired private ResourceLoader resources;
    @Autowired private CompactReportDataSourceBuilder dataSourceBuilder;
    @Autowired private JfkDataService dataService;
    @Autowired private JfkPdfRenderer renderer;
    @Autowired private JfkSignatureValueResolver signatures;
    @Autowired private SettingsStore settingsStore;
    @Autowired private PatientMonitoringService patientMonitoringService;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private PatientTubeService patientTubeService;
    @Autowired private TubeService tubeService;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
}
