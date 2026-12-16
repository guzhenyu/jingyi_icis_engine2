package com.jingyicare.jingyi_icis_engine.service.nursingrecords;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddTubeTypeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddTubeTypeResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingRecordShortcuts2Req;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingRecordShortcuts2Resp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewPatientTubeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NrShortcutBalancesPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.StrKeyValPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceRecordCollector;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientTubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.DrainageParamCode;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class NursingRecordShortcutStatsDayTests extends TestsBase {
    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
        if (seededHourlyOutputParam) monitoringParams.deleteById(MonEnums.NET_HOURLY_OUT_CODE);
    }

    @Test
    void shortcut2UsesSelectedLocalDateAndLeavesAdjacentStatisticsUnchanged() {
        long pid = seedPatient();
        LocalDate adjacentDay = DAY.plusDays(1);
        LocalDateTime start = at(DAY, 8);
        LocalDateTime lastHour = at(adjacentDay, 7);
        LocalDateTime end = at(adjacentDay, 8);
        LocalDateTime adjacentNewOutput = at(adjacentDay, 9);
        String tubeCode = insertTube(pid, at(adjacentDay, 6));
        addOutput(pid, FIXED_OUTPUT, 11, at(DAY, 7));
        addOutput(pid, FIXED_OUTPUT, 20, start);
        addOutput(pid, FIXED_OUTPUT, 30, lastHour);
        addOutput(pid, tubeCode, 80, lastHour);
        addOutput(pid, FIXED_OUTPUT, 70, end);

        shortcuts(pid, at(adjacentDay, 6));
        long adjacentDailyId = assertDailyOutput(pid, adjacentDay, 180);
        long adjacentHourlyId = assertHourlyOutput(pid, end, 70);
        addOutput(pid, FIXED_OUTPUT, 9, adjacentNewOutput);

        // 请求时间的 UTC 日期仍是前一天，且所选日期的统计起点为 08:00。
        List<NrShortcutBalancesPB> rows = shortcuts(pid, at(DAY, 6));
        MedicationIntakeService intake = AopTestUtils.getUltimateTargetObject(medication);
        verify(intake).refreshMedicationIntake(
            eq(pid), eq(DEPT_ID), eq(new RecordTimeRange(start, end)), anyString(), isNull());
        DeviceRecordCollector collector = AopTestUtils.getUltimateTargetObject(deviceCollector);
        verifyNoInteractions(collector);
        assertThat(rows).extracting(row ->
            TimeUtils.fromIso8601String(row.getEffectiveTimeIso8601(), "UTC"))
            .containsExactly(start, lastHour);
        assertThat(rows.getFirst().getOutDetailsList())
            .extracting(StrKeyValPB::getKey, detail -> Double.parseDouble(detail.getVal()))
            .containsExactly(tuple(FIXED_OUTPUT_NAME, 20d));
        assertThat(rows.getLast().getOutDetailsList())
            .extracting(StrKeyValPB::getKey, detail -> Double.parseDouble(detail.getVal()))
            .containsExactlyInAnyOrder(tuple(FIXED_OUTPUT_NAME, 30d), tuple(TUBE_NAME, 80d));
        assertThat(rows.getLast().getAccOutDetailsList())
            .extracting(StrKeyValPB::getKey, detail -> Double.parseDouble(detail.getVal()))
            .containsExactlyInAnyOrder(tuple(FIXED_OUTPUT_NAME, 50d), tuple(TUBE_NAME, 80d));
        assertThat(rows).extracting(
            row -> Double.parseDouble(row.getOutMl()), row -> Double.parseDouble(row.getAccOutMl()))
            .containsExactly(tuple(20d, 20d), tuple(110d, 130d));

        assertHourlyOutput(pid, start, 20);
        assertHourlyOutput(pid, lastHour, 110);
        assertDailyOutput(pid, DAY, 130);
        assertThat(hourlyOutput(pid, at(DAY, 7))).isEmpty();
        assertThat(assertHourlyOutput(pid, end, 70)).isEqualTo(adjacentHourlyId);
        assertThat(assertDailyOutput(pid, adjacentDay, 180)).isEqualTo(adjacentDailyId);
        assertThat(hourlyOutput(pid, adjacentNewOutput)).isEmpty();
    }

    private long seedPatient() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        if (!monitoringParams.existsById(MonEnums.NET_HOURLY_OUT_CODE)) {
            monitoringParams.saveAndFlush(MonMapper.toMonitoringParamEntity(
                MonitoringParamPB.newBuilder().setCode(MonEnums.NET_HOURLY_OUT_CODE)
                    .setName("每小时出量").setBalanceType(MonEnums.BALANCE_TYPE_OUT)
                    .setValueMeta(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT)
                        .setDecimalPlaces(2).setUnit("ml")).build()));
            seededHourlyOutputParam = true;
        }
        departments.save(new RbacDepartment(DEPT_ID, DEPT_ID));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(DEPT_ID)), () -> {
            deptMonMetaService.initDept(DEPT_ID);
            return null;
        });
        shifts.saveAll(List.of(shift(DAY, 8), shift(DAY.plusDays(1), 6)));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            612L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT_ID);
        patient.setAdmissionTime(at(DAY.minusDays(2), 0));
        patient.setDischargeTime(null);
        return patients.save(patient).getId();
    }

    private BalanceStatsShift shift(LocalDate date, int startHour) {
        LocalDateTime effectiveTime = at(date, 0);
        return BalanceStatsShift.builder().deptId(DEPT_ID).startHour(startHour).monStartHour(8)
            .halfDayShiftHours(12).effectiveTime(effectiveTime).isDeleted(false)
            .modifiedAt(effectiveTime).build();
    }

    private String insertTube(long pid, LocalDateTime insertedAt) {
        String drainageType = config.getTube().getDrainageTubeType();
        AddTubeTypeReq typeRequest = AddTubeTypeReq.newBuilder().setDepartmentId(DEPT_ID)
            .setTubeType(TubeTypePB.newBuilder().setType(drainageType).setName(TUBE_NAME)
                .setDisplayOrder(1)).build();
        AddTubeTypeResp type = tubeService.addTubeType(ProtoUtils.protoToJson(typeRequest));
        assertThat(type.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        NewPatientTubeReq insert = NewPatientTubeReq.newBuilder().setPid(pid)
            .setTubeTypeId(type.getAddedTubeTypeId()).setTubeName(TUBE_NAME)
            .setInsertedAtIso8601(iso(insertedAt)).build();
        assertThat(patientTubes.newPatientTube(ProtoUtils.protoToJson(insert)).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        return DrainageParamCode.getMonitoringParamCode(drainageType, TUBE_NAME);
    }

    private void addOutput(long pid, String code, float value, LocalDateTime utc) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(DEPT_ID).setParamCode(code).setRecordedAtIso8601(iso(utc))
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        assertThat(webApi.addPatientMonitoringRecord(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private List<NrShortcutBalancesPB> shortcuts(long pid, LocalDateTime shiftStartUtc) {
        GetNursingRecordShortcuts2Req request = GetNursingRecordShortcuts2Req.newBuilder()
            .setPid(pid).setShiftStartIso8601(iso(shiftStartUtc)).build();
        GetNursingRecordShortcuts2Resp response =
            webApi.getNursingRecordShortcuts2(ProtoUtils.protoToJson(request));
        assertThat(response.getRt().getCode()).as("%s", response.getRt().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        return response.getBalanceList();
    }

    private Optional<PatientMonitoringRecord> hourlyOutput(long pid, LocalDateTime utc) {
        return records.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.NET_HOURLY_OUT_CODE, utc);
    }

    private long assertHourlyOutput(long pid, LocalDateTime utc, float expected) {
        PatientMonitoringRecord row = hourlyOutput(pid, utc).orElseThrow();
        assertThat(ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue().getFloatVal())
            .isEqualTo(expected);
        return row.getId();
    }

    private long assertDailyOutput(long pid, LocalDate date, float expected) {
        PatientMonitoringRecordStatsDaily row = dailyStats
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(date, 0)).orElseThrow();
        assertThat(ProtoUtils.decodeGenericValue(row.getParamValue()).getFloatVal())
            .isEqualTo(expected);
        return row.getId();
    }

    private LocalDateTime at(LocalDate date, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, 0), config.getZoneId());
    }

    private String iso(LocalDateTime utc) {
        return TimeUtils.toIso8601String(utc, "UTC");
    }

    private static final String DEPT_ID = "nursing-shortcut-stats-day";
    private static final String FIXED_OUTPUT = "test_param3_out";
    private static final String FIXED_OUTPUT_NAME = "测试参数3";
    private static final String TUBE_NAME = "ShortcutDrainage";
    private static final LocalDate DAY = LocalDate.of(2025, 1, 18);

    private boolean seededHourlyOutputParam;
    @Autowired private Config config;
    @Autowired private WebApiService webApi;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private PatientTubeService patientTubes;
    @Autowired private TubeService tubeService;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private MonitoringParamRepository monitoringParams;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
    @SpyBean private MedicationIntakeService medication;
    @SpyBean private DeviceRecordCollector deviceCollector;
}
