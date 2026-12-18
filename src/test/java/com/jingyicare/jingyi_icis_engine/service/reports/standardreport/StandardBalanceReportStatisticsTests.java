package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddDeptMonitoringGroupParamReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddDeptMonitoringGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddTubeTypeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddTubeTypeResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetMonitoringReportResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewPatientTubeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewPatientTubeResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.RemovePatientTubeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.IdResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.DepartmentRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientService;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportService;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.tubes.DrainageParamCode;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientTubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeService;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class StandardBalanceReportStatisticsTests extends TestsBase {
    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void balancePdfKeepsItsLayoutWithoutTotalsWhenThereAreOnlyObservations(
        @TempDir Path directory
    ) throws IOException {
        PatientRecord patient = seedPatient(7, 613L);
        recordValue(patient, "test_param5_in", 73.5f, at(DAY, 9));
        String pdf = printDay(directory, patient, DAY, MonEnums.GROUP_TYPE_BALANCE);
        assertThat(pdf.replaceAll("\\s+", "")).contains("平衡单", "测试参数3")
            .doesNotContain("合计", "73.5");
        assertThat(dailyStats.findByPidAndIsDeletedFalse(patient.getId())).isEmpty();
    }

    @Test
    void observationPdfUsesTheObservationLayoutAndLeavesBalancesUntouched(
        @TempDir Path directory
    ) throws IOException {
        PatientRecord patient = seedPatient(8, 668L);
        String deptId = patient.getDeptId();
        IdResp group = deptMonMetaService.addDeptMonitoringGroup(ProtoUtils.protoToJson(
            AddDeptMonitoringGroupReq.newBuilder().setDepartmentId(deptId)
                .setName("观察组").setGroupType(MonEnums.GROUP_TYPE_MONITORING).build()));
        assertThat(group.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        IdResp param = deptMonMetaService.addDeptMonitoringGroupParam(ProtoUtils.protoToJson(
            AddDeptMonitoringGroupParamReq.newBuilder().setDeptId(deptId)
                .setDeptMonitoringGroupId(group.getId()).setCode("test_param5_in").build()));
        assertThat(param.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        recordValue(patient, "test_param5_in", 73.5f, at(DAY, 9));
        recordValue(patient, FIXED_OUTPUT, 149, at(DAY, 10));
        // 模拟尚无快照的患者，避免同秒内写入和打印触发保守刷新。
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", patient.getId());
        assertThat(patientGroups.findByPid(patient.getId())).isEmpty();

        String pdf = printDay(directory, patient, DAY, MonEnums.GROUP_TYPE_MONITORING);
        // PDFBox 对旋转页面可能逐字换行。仅对标题、行名忽略空白，保留数字的单元格边界。
        assertThat(pdf.replaceAll("\\s+", "")).contains("观察项单", "观察组", "测试参数5")
            .doesNotContain("平衡单");
        assertThat(pdf).contains("73.5").doesNotContain("149");
        assertThat(dailyStats.findByPidAndIsDeletedFalse(patient.getId())).isEmpty();
        assertThat(hourlyOutput(patient.getId(), at(DAY, 8), at(DAY.plusDays(1), 8))).isEmpty();
        // 绕过业务失效，复印时应继续展示首次打印的临床快照。
        assertThat(jdbc.update("""
            UPDATE patient_monitoring_records SET param_value_str = '912.5'
            WHERE pid = ? AND monitoring_param_code = 'test_param5_in'
            """, patient.getId())).isOne();
        assertThat(printDay(directory, patient, DAY, MonEnums.GROUP_TYPE_MONITORING))
            .contains("73.5").doesNotContain("912.5");
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 10})
    void printsOverlappingOrSeparatedDaysWithoutPersistingTotals(
        int cutoverHour, @TempDir Path directory
    ) throws IOException {
        PatientRecord patient = seedPatient(cutoverHour, cutoverHour == 6 ? 609L : 629L);
        long pid = patient.getId();
        LocalDate previous = DAY.minusDays(1);
        LocalDateTime previousOutput = at(previous, 9);
        LocalDateTime beforeCutover = at(DAY, 5);
        LocalDateTime previousEnd = at(DAY, 8);
        LocalDateTime cutoverStart = at(DAY, cutoverHour);
        LocalDateTime earlyHour = at(DAY, cutoverHour + 1);
        LocalDateTime lastHour = at(DAY.plusDays(1), cutoverHour - 1);
        LocalDateTime cutoverEnd = at(DAY.plusDays(1), cutoverHour);
        String tubeCode = addEarlyDrainage(patient, cutoverStart, earlyHour.plusMinutes(20));
        recordValue(patient, FIXED_OUTPUT, 25, previousOutput);
        recordValue(patient, FIXED_OUTPUT, 24, beforeCutover);
        recordValue(patient, FIXED_OUTPUT, 43, previousEnd);
        recordValue(patient, FIXED_OUTPUT, 12, cutoverStart);
        recordValue(patient, tubeCode, 81, earlyHour);
        recordValue(patient, FIXED_OUTPUT, 14, earlyHour);
        recordValue(patient, FIXED_OUTPUT, 37, lastHour);
        recordValue(patient, FIXED_OUTPUT, 149, cutoverEnd);
        recordValue(patient, "test_param1_in", 19, earlyHour);
        recordValue(patient, "test_param1_in", 13, lastHour);

        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        boolean overlaps = cutoverHour == 6;
        String cutoverPdf = printDay(directory, patient, DAY, MonEnums.GROUP_TYPE_BALANCE);
        assertThat(cutoverPdf.replaceAll("\\s+", "")).contains("平衡单").doesNotContain("观察项单");
        assertThat(cutoverPdf).containsSubsequence(clock(cutoverHour), clock(cutoverHour + 1),
            clock(cutoverHour + 2), clock(cutoverHour - 1))
            .contains(TUBE_NAME, "81", "95", "37").doesNotContain("149");
        assertThat(hourlyOutput(pid, at(previous, 8), cutoverStart)).isEmpty();
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isEmpty();

        List<Tuple> expectedCutover = new ArrayList<>(List.of(tuple(cutoverStart, 12f),
            tuple(earlyHour, 95f), tuple(lastHour, 37f)));
        if (overlaps) expectedCutover.add(tuple(previousEnd, 43f));
        List<MonitoringRecordFact> cutoverHours = hourlyFacts(patient, DAY);
        assertHourlyValues(cutoverHours, MonEnums.NET_HOURLY_OUT_CODE, expectedCutover,
            overlaps ? 187 : 144);
        assertHourlyValues(cutoverHours, MonEnums.NET_HOURLY_IN_CODE,
            List.of(tuple(earlyHour, 19f), tuple(lastHour, 13f)), 32);

        String previousPdf =
            printDay(directory, patient, previous, MonEnums.GROUP_TYPE_BALANCE);
        assertThat(previousPdf).contains("25", "24").doesNotContain("149");
        if (overlaps) {
            assertThat(previousPdf).contains(TUBE_NAME, "81", "95");
        } else {
            assertThat(previousPdf).doesNotContain(TUBE_NAME);
        }
        List<Tuple> expectedPrevious = new ArrayList<>(List.of(tuple(previousOutput, 25f),
            tuple(beforeCutover, 24f)));
        if (overlaps) {
            expectedPrevious.addAll(List.of(tuple(cutoverStart, 12f), tuple(earlyHour, 95f)));
        }
        assertHourlyValues(hourlyFacts(patient, previous), MonEnums.NET_HOURLY_OUT_CODE,
            expectedPrevious, overlaps ? 156 : 49);
        assertThat(hourlyOutput(pid, at(previous, 8), cutoverEnd.plusHours(1))).isEmpty();
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isEmpty();

        // 复印使用热快照，绕过失效直接改动原表，不应改变已经生成的小时合计。
        assertThat(jdbc.update("""
            UPDATE patient_monitoring_records SET is_deleted = true
            WHERE pid = ? AND monitoring_param_code = ? AND effective_time = ?
            """, pid, FIXED_OUTPUT, earlyHour)).isOne();
        assertThat(printDay(directory, patient, DAY, MonEnums.GROUP_TYPE_BALANCE))
            .contains(TUBE_NAME, "81", "95", "37").doesNotContain("149");
        assertThat(hourlyFacts(patient, DAY)).isEqualTo(cutoverHours);
    }

    private String printDay(
        Path directory, PatientRecord patient, LocalDate day, int groupType
    ) throws IOException {
        ReportProperties properties = new ReportProperties();
        properties.setRootPath(directory.toString());
        properties.getMonitoring().setVersion("standard");
        ReportService reports = new ReportService(properties, protoService, userQuery,
            patientService, patientReader, List.of(generator), null, null, null, null);
        GetPatientMonitoringGroupsReq rawRequest = GetPatientMonitoringGroupsReq.newBuilder()
            .setPid(patient.getId()).setDeptId(patient.getDeptId())
            .setGroupType(groupType)
            .setQueryStartIso8601(iso(at(day, 8)))
            .setQueryEndIso8601(iso(at(day.plusDays(1), 8).minusMinutes(1))).build();
        List<String> versions = businessVersions(patient.getId());
        GetMonitoringReportResp result = reports.getMonitoringReport(
            ProtoUtils.protoToJson(rawRequest));
        assertThat(businessVersions(patient.getId())).isEqualTo(versions);
        assertThat(result.getRt().getCode()).as("%s", result.getRt().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        String date = day.format(DateTimeFormatter.BASIC_ISO_DATE);
        String type = groupType == MonEnums.GROUP_TYPE_BALANCE ? "balance" : "monitoring";
        assertThat(result.getPdfUrl()).isEqualTo("202501/" + patient.getId() + "_"
            + patient.getIcuName() + "_" + date + "_" + type + "_report.pdf");
        Path pdfPath = directory.resolve(result.getPdfUrl());
        try (PDDocument pdf = Loader.loadPDF(pdfPath.toFile())) {
            return new PDFTextStripper().getText(pdf);
        }
    }

    private List<PatientMonitoringRecord> hourlyOutput(
        long pid, LocalDateTime start, LocalDateTime end
    ) {
        return records.findByPidAndParamCodeAndEffectiveTimeRange(
            pid, MonEnums.NET_HOURLY_OUT_CODE, start, end);
    }

    private List<String> businessVersions(long pid) {
        // xmin 可检测值相同的重复写入，含已软删除记录。
        return jdbc.queryForList("""
            SELECT 'record:' || id || ':' || xmin::text AS version
              FROM patient_monitoring_records WHERE pid = ?
            UNION ALL
            SELECT 'daily:' || id || ':' || xmin::text
              FROM patient_monitoring_record_stats_daily WHERE pid = ?
            UNION ALL
            SELECT 'group:' || id || ':' || xmin::text
              FROM patient_monitoring_groups WHERE pid = ?
            ORDER BY version
            """, String.class, pid, pid, pid);
    }

    private List<MonitoringRecordFact> hourlyFacts(PatientRecord patient, LocalDate day) {
        String dept = patient.getDeptId();
        return reportReader.readStandard(patient.getId(), dept, resolver.resolveByDate(day, dept))
            .balance().hourlyFacts();
    }

    private void assertHourlyValues(
        List<MonitoringRecordFact> facts, String code, List<Tuple> expected, int total
    ) {
        List<MonitoringRecordFact> hours = facts.stream()
            .filter(fact -> code.equals(fact.paramCode())).toList();
        assertThat(hours).extracting(MonitoringRecordFact::effectiveTime,
            row -> row.value().getValue().getFloatVal())
            .containsExactlyInAnyOrderElementsOf(expected);
        assertThat(hours.stream().mapToDouble(row -> row.value().getValue().getFloatVal()).sum())
            .isEqualTo(total);
    }

    private PatientRecord seedPatient(int cutoverHour, long patientKey) {
        String deptId = DEPT_ID + "-" + cutoverHour;
        Department dept = new Department();
        dept.setDeptId(deptId);
        dept.setName("ICU Standard Balance Test " + cutoverHour);
        dept.setAbbreviation("ICU");
        dept.setHospitalName("Test Hospital");
        departments.save(dept);
        rbacDepartments.save(new RbacDepartment(deptId, deptId));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(deptId)), () -> {
            deptMonMetaService.initDept(deptId);
            return null;
        });
        shifts.saveAll(List.of(shift(deptId, DAY.minusDays(1), 8),
            shift(deptId, DAY, cutoverHour)));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            patientKey, PatientEnums.ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(at(DAY.minusDays(2), 0));
        patient.setDischargeTime(null);
        return patients.save(patient);
    }

    private BalanceStatsShift shift(String deptId, LocalDate day, int startHour) {
        LocalDateTime effectiveTime = at(day, 0);
        return BalanceStatsShift.builder().deptId(deptId).startHour(startHour).monStartHour(8)
            .halfDayShiftHours(12).effectiveTime(effectiveTime).isDeleted(false)
            .modifiedAt(effectiveTime).build();
    }

    private String addEarlyDrainage(
        PatientRecord patient, LocalDateTime insertedAt, LocalDateTime removedAt
    ) {
        String drainageType = config.getTube().getDrainageTubeType();
        AddTubeTypeReq typeRequest = AddTubeTypeReq.newBuilder()
            .setDepartmentId(patient.getDeptId())
            .setTubeType(TubeTypePB.newBuilder().setType(drainageType).setName(TUBE_NAME)
                .setDisplayOrder(1)).build();
        AddTubeTypeResp type = tubeService.addTubeType(ProtoUtils.protoToJson(typeRequest));
        assertThat(type.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        NewPatientTubeReq insert = NewPatientTubeReq.newBuilder().setPid(patient.getId())
            .setTubeTypeId(type.getAddedTubeTypeId()).setTubeName(TUBE_NAME)
            .setInsertedAtIso8601(iso(insertedAt)).build();
        NewPatientTubeResp tube = patientTubes.newPatientTube(ProtoUtils.protoToJson(insert));
        assertThat(tube.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        RemovePatientTubeReq remove = RemovePatientTubeReq.newBuilder()
            .setPatientTubeRecordId(tube.getId()).setRemovedAtIso8601(iso(removedAt)).build();
        assertThat(patientTubes.removePatientTube(ProtoUtils.protoToJson(remove)).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        return DrainageParamCode.getMonitoringParamCode(drainageType, TUBE_NAME);
    }

    private void recordValue(PatientRecord patient, String code, float value, LocalDateTime utc) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(patient.getId()).setDeptId(patient.getDeptId()).setParamCode(code)
            .setRecordedAtIso8601(iso(utc))
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        assertThat(patientMonitoringService
            .addPatientMonitoringRecord(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private String clock(int hour) {
        return String.format(Locale.ROOT, "%02d:00", hour);
    }

    private LocalDateTime at(LocalDate day, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(day.atTime(hour, 0), config.getZoneId());
    }

    private String iso(LocalDateTime utc) {
        return TimeUtils.toIso8601String(utc, "UTC");
    }

    private static final String DEPT_ID = "standard-balance-cutover-test";
    private static final String FIXED_OUTPUT = "test_param3_out";
    private static final String TUBE_NAME = "EarlyTube";
    private static final LocalDate DAY = LocalDate.of(2025, 1, 19);

    @Autowired private Config config;
    @Autowired private ConfigProtoService protoService;
    @Autowired private UserQuery userQuery;
    @Autowired private PatientService patientService;
    @Autowired private PatientReader patientReader;
    @Autowired private StandardMonitoringReportGenerator generator;
    @Autowired private NursingReportReader reportReader;
    @Autowired private StatsDayWindowResolver resolver;
    @Autowired private PatientMonitoringGroupRepository patientGroups;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PatientMonitoringService patientMonitoringService;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private PatientTubeService patientTubes;
    @Autowired private TubeService tubeService;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private DepartmentRepository departments;
    @Autowired private RbacDepartmentRepository rbacDepartments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
}
