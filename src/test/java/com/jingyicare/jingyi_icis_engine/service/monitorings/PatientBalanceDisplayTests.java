package com.jingyicare.jingyi_icis_engine.service.monitorings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringCodeRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientTubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeSetting;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class PatientBalanceDisplayTests extends TestsBase {
    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void pageHidesTubeRemovedBeforeClinicalDayWithoutDroppingItsStoredOutput() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        departments.save(new RbacDepartment(DEPT_ID, DEPT_ID));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(DEPT_ID)), () -> {
            deptMonMetaService.initDept(DEPT_ID);
            return null;
        });
        shifts.save(BalanceStatsShift.builder().deptId(DEPT_ID).startHour(7).monStartHour(7)
            .effectiveTime(at(0, 0)).isDeleted(false).modifiedAt(at(0, 0)).build());
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            607L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT_ID);
        patient.setAdmissionTime(at(0, 0).minusDays(1));
        long pid = patients.save(patient).getId();
        String tubeCode = seedRemovedTube(pid);

        // 管道行不出现在页面，07:20 的量和 09:00 的补录仍计入日统计。
        addOutput(pid, tubeCode, 20, at(7, 20));
        addOutput(pid, tubeCode, 80, at(9, 0));
        addOutput(pid, FIXED_OUTPUT, 40, at(9, 0));
        addOutput(pid, FIXED_OUTPUT, 30, at(23, 0));

        String rawRequest = balanceRequest(pid, 7, 16);
        assertThat(outputGroup(metadata.getPatientMonitoringGroupsForNursingReport(rawRequest))
            .getParamList())
            .extracting(MonitoringParamPB::getCode).contains(tubeCode);
        MonitoringGroupBetaPB pageGroup =
            outputGroup(webApi.getPatientMonitoringGroups(rawRequest));
        assertThat(pageGroup.getParamList()).extracting(MonitoringParamPB::getCode)
            .contains(FIXED_OUTPUT).doesNotContain(tubeCode);

        assertDisplayedOutput(balanceRequest(pid, 8, 16), pageGroup.getId(), tubeCode, 40);
        assertStoredOutput(pid);
        assertDisplayedOutput(balanceRequest(pid, 22, 8), pageGroup.getId(), tubeCode, 30);
        assertStoredOutput(pid);

        lockExecutor.execute(List.of(LockKeys.deptSystemSettings(
            DEPT_ID, SettingsStore.GET_DEPT_MONITORING_SETTINGS)), () -> {
                settingsStore.saveDeptMonitoringSettingsPB(DEPT_ID,
                    DeptMonitoringSettingsPB.newBuilder()
                        .setHeadCustomTimePointGraceMinutes(40).build(), "admin");
                return null;
            });
        assertThat(outputGroup(webApi.getPatientMonitoringGroups(balanceRequest(pid, 8, 16)))
            .getParamList()).extracting(MonitoringParamPB::getCode).contains(tubeCode);
    }

    private String seedRemovedTube(long pid) {
        String drainageType = config.getTube().getDrainageTubeType();
        AddTubeTypeReq addType = AddTubeTypeReq.newBuilder().setDepartmentId(DEPT_ID)
            .setTubeType(TubeTypePB.newBuilder().setType(drainageType).setName(TUBE_NAME)
                .setDisplayOrder(1))
            .build();
        AddTubeTypeResp type = tubeService.addTubeType(ProtoUtils.protoToJson(addType));
        assertThat(type.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        NewPatientTubeReq insert = NewPatientTubeReq.newBuilder().setPid(pid)
            .setTubeTypeId(type.getAddedTubeTypeId()).setTubeName(TUBE_NAME)
            .setInsertedAtIso8601(iso(at(6, 0)))
            .build();
        NewPatientTubeResp tube = patientTubeService.newPatientTube(ProtoUtils.protoToJson(insert));
        assertThat(tube.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        RemovePatientTubeReq remove = RemovePatientTubeReq.newBuilder()
            .setPatientTubeRecordId(tube.getId()).setRemovedAtIso8601(iso(at(7, 20))).build();
        assertThat(patientTubeService.removePatientTube(ProtoUtils.protoToJson(remove))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return TubeSetting.getMonitoringParamCode(drainageType, TUBE_NAME);
    }

    private void addOutput(long pid, String code, float value, LocalDateTime utc) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(DEPT_ID).setParamCode(code).setRecordedAtIso8601(iso(utc))
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        assertThat(webApi.addPatientMonitoringRecord(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private MonitoringGroupBetaPB outputGroup(GetPatientMonitoringGroupsResp response) {
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response.getMonitoringGroupList().stream()
            .filter(group -> group.getBalanceRole() == MonEnums.BALANCE_TYPE_OUT)
            .findFirst().orElseThrow();
    }

    private void assertDisplayedOutput(String request, int groupId, String tubeCode, float total) {
        GetPatientMonitoringRecordsResp response = webApi.getPatientMonitoringRecords(request);
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        List<MonitoringCodeRecordsPB> output = response.getGroupRecordsList().stream()
            .filter(group -> group.getDeptMonitoringGroupId() == groupId)
            .findFirst().orElseThrow().getCodeRecordsList();
        assertThat(output).extracting(MonitoringCodeRecordsPB::getParamCode)
            .contains(FIXED_OUTPUT).doesNotContain(tubeCode);
        MonitoringCodeRecordsPB summary = output.stream()
            .filter(record -> record.getParamCode().equals(MonEnums.PARAM_CODE_SUMMARY))
            .findFirst().orElseThrow();
        assertThat(summary.getRecordValueList().stream()
            .filter(record -> record.getRecordedAtIso8601().isEmpty()))
            .singleElement().satisfies(record -> assertThat(record.getValue().getFloatVal())
                .isEqualTo(total));
    }

    private void assertStoredOutput(long pid) {
        List<PatientMonitoringRecord> hourly = records.findByPidAndParamCodeAndEffectiveTimeRange(
            pid, MonEnums.NET_HOURLY_OUT_CODE, at(7, 0), at(7, 0).plusDays(1));
        assertThat(hourly).extracting(PatientMonitoringRecord::getEffectiveTime,
            record -> ProtoUtils.decodeMonitoringValue(record.getParamValue())
                .getValue().getFloatVal()).containsExactlyInAnyOrder(
            tuple(at(7, 20), 20f), tuple(at(9, 0), 120f), tuple(at(23, 0), 30f));
        PatientMonitoringRecordStatsDaily day = dailyStats
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(0, 0)).orElseThrow();
        assertThat(ProtoUtils.decodeGenericValue(day.getParamValue()).getFloatVal())
            .isEqualTo(170f);
    }

    private String balanceRequest(long pid, int startHour, int endHour) {
        LocalDateTime endUtc = at(endHour, 0);
        if (endHour <= startHour) endUtc = endUtc.plusDays(1);
        return ProtoUtils.protoToJson(GetPatientMonitoringGroupsReq.newBuilder().setPid(pid)
            .setDeptId(DEPT_ID).setGroupType(MonEnums.GROUP_TYPE_BALANCE)
            .setQueryStartIso8601(iso(at(startHour, 0))).setQueryEndIso8601(iso(endUtc))
            .build());
    }

    private LocalDateTime at(int hour, int minute) {
        return TimeUtils.getUtcFromLocalDateTime(DAY.atTime(hour, minute), config.getZoneId());
    }

    private String iso(LocalDateTime utc) {
        return TimeUtils.toIso8601String(utc, config.getZoneId());
    }

    private static final String DEPT_ID = "patient-balance-display-test";
    private static final String FIXED_OUTPUT = "test_param3_out";
    private static final String TUBE_NAME = "BalanceDisplayTestDrainage";
    private static final LocalDate DAY = LocalDate.of(2025, 1, 18);

    @Autowired private Config config;
    @Autowired private WebApiService webApi;
    @Autowired private PatientMonMetaService metadata;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private PatientTubeService patientTubeService;
    @Autowired private TubeService tubeService;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private SettingsStore settingsStore;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
}
