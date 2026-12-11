package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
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
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientService;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportService;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientTubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeSetting;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class StandardBalanceReportStatisticsTests extends TestsBase {
    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rendersDetailsAndSubtotalsFromTheSelectedStatisticsDay(@TempDir Path directory)
        throws IOException {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        PatientRecord patient = seedPatient();
        long pid = patient.getId();
        LocalDateTime earlyHour = at(DAY, 7);
        LocalDateTime lastHour = at(DAY.plusDays(1), 5);
        LocalDateTime end = at(DAY.plusDays(1), 6);
        String tubeCode = addEarlyDrainage(pid, earlyHour.plusMinutes(20));
        recordOutput(pid, tubeCode, 81, earlyHour);
        recordOutput(pid, FIXED_OUTPUT, 14, earlyHour);
        recordOutput(pid, FIXED_OUTPUT, 37, lastHour);
        recordOutput(pid, FIXED_OUTPUT, 49, end);

        LocalDateTime requestStart = at(DAY, 0);
        LocalDateTime requestEnd = at(DAY.plusDays(1), 0).minusMinutes(1);
        GetPatientMonitoringGroupsReq rawRequest = GetPatientMonitoringGroupsReq.newBuilder()
            .setPid(pid).setDeptId(DEPT_ID).setGroupType(MonEnums.GROUP_TYPE_BALANCE)
            .setQueryStartIso8601(iso(requestStart)).setQueryEndIso8601(iso(requestEnd)).build();
        ReportProperties properties = new ReportProperties();
        properties.setRootPath(directory.toString());
        properties.getMonitoring().setVersion("standard");
        ReportService reports = new ReportService(properties, protoService, userQuery,
            patientService, patientReader, List.of(generator), null, null, null, null);
        GetMonitoringReportResp result = reports.getMonitoringReport(
            ProtoUtils.protoToJson(rawRequest));

        assertThat(result.getRt().getCode()).as("%s", result.getRt().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(result.getPdfUrl()).isEqualTo(
            "202501/" + pid + "_" + patient.getIcuName() + "_20250119_balance_report.pdf");

        Path pdfPath = directory.resolve(result.getPdfUrl());
        try (PDDocument pdf = Loader.loadPDF(pdfPath.toFile())) {
            String text = new PDFTextStripper().getText(pdf);
            assertThat(text).containsSubsequence("06:00", "07:00", "08:00", "05:00")
                .contains(TUBE_NAME, "81", "95", "37").doesNotContain("49");
        }
        List<PatientMonitoringRecord> hourly = records.findByPidAndParamCodeAndEffectiveTimeRange(
            pid, MonEnums.NET_HOURLY_OUT_CODE, at(DAY, 6), end.plusHours(2));
        assertThat(hourly).extracting(PatientMonitoringRecord::getEffectiveTime,
            row -> ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue().getFloatVal())
            .containsExactlyInAnyOrder(tuple(earlyHour, 95f), tuple(lastHour, 37f));
        PatientMonitoringRecordStatsDaily daily = dailyStats
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(DAY, 0)).orElseThrow();
        assertThat(ProtoUtils.decodeGenericValue(daily.getParamValue()).getFloatVal())
            .isEqualTo(132);
    }

    private PatientRecord seedPatient() {
        Department dept = new Department();
        dept.setDeptId(DEPT_ID);
        dept.setName("ICU Standard Balance Test");
        dept.setAbbreviation("ICU");
        dept.setHospitalName("Test Hospital");
        departments.save(dept);
        rbacDepartments.save(new RbacDepartment(DEPT_ID, DEPT_ID));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(DEPT_ID)), () -> {
            deptMonMetaService.initDept(DEPT_ID);
            return null;
        });
        shifts.saveAll(List.of(shift(DAY.minusDays(1), 8), shift(DAY, 6)));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            609L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT_ID);
        patient.setAdmissionTime(at(DAY.minusDays(2), 0));
        patient.setDischargeTime(null);
        return patients.save(patient);
    }

    private BalanceStatsShift shift(LocalDate day, int startHour) {
        LocalDateTime effectiveTime = at(day, 0);
        return BalanceStatsShift.builder().deptId(DEPT_ID).startHour(startHour).monStartHour(8)
            .halfDayShiftHours(12).effectiveTime(effectiveTime).isDeleted(false)
            .modifiedAt(effectiveTime).build();
    }

    private String addEarlyDrainage(long pid, LocalDateTime removedAt) {
        String drainageType = config.getTube().getDrainageTubeType();
        AddTubeTypeReq typeRequest = AddTubeTypeReq.newBuilder().setDepartmentId(DEPT_ID)
            .setTubeType(TubeTypePB.newBuilder().setType(drainageType).setName(TUBE_NAME)
                .setDisplayOrder(1)).build();
        AddTubeTypeResp type = tubeService.addTubeType(ProtoUtils.protoToJson(typeRequest));
        assertThat(type.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        NewPatientTubeReq insert = NewPatientTubeReq.newBuilder().setPid(pid)
            .setTubeTypeId(type.getAddedTubeTypeId()).setTubeName(TUBE_NAME)
            .setInsertedAtIso8601(iso(at(DAY, 6))).build();
        NewPatientTubeResp tube = patientTubes.newPatientTube(ProtoUtils.protoToJson(insert));
        assertThat(tube.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        RemovePatientTubeReq remove = RemovePatientTubeReq.newBuilder()
            .setPatientTubeRecordId(tube.getId()).setRemovedAtIso8601(iso(removedAt)).build();
        assertThat(patientTubes.removePatientTube(ProtoUtils.protoToJson(remove)).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        return TubeSetting.getMonitoringParamCode(drainageType, TUBE_NAME);
    }

    private void recordOutput(long pid, String code, float value, LocalDateTime utc) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(DEPT_ID).setParamCode(code).setRecordedAtIso8601(iso(utc))
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        assertThat(patientMonitoringService
            .addPatientMonitoringRecord(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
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
