package com.jingyicare.jingyi_icis_engine.service.monitorings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringRecordValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.BalanceDaySnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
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
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientTubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.DrainageParamCode;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class PatientBalanceDisplayTests extends TestsBase {
    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void pageKeepsOutputAtTheStartOfTheAdmissionHour() {
        String deptId = "page-balance-admission";
        long pid = seedPatient(deptId, 665L, at(14, 30));
        saveStatsShift(deptId, DAY, 8);

        LocalDateTime hour = at(14, 0);
        addOutput(pid, deptId, FIXED_OUTPUT, 40, hour);
        assertFixedPageOutput(pid, deptId, at(8, 0), at(16, 0),
            tuple(iso(hour), 40f), tuple("", 40f));
        assertHourlyOutput(pid, at(8, 0), at(16, 0), tuple(hour, 40f));
        assertDailyOutput(pid, DAY, 40);
    }

    @Test
    void pageKeepsTheLayoutAndRecordedZeroButReturnsNoRowsAfterDeletingTheLastOutput() {
        String deptId = "page-balance-empty";
        long pid = seedPatient(deptId, 608L);
        saveStatsShift(deptId, DAY, 8);
        GetPatientMonitoringGroupsReq request = balanceQuery(pid, deptId, at(8, 0), at(16, 0));
        MonitoringGroupBetaPB output = pageOutputGroup(request);
        assertThat(output.getParamList()).extracting(MonitoringParamPB::getCode)
            .contains(FIXED_OUTPUT);
        assertThat(pageRecords(request).getGroupRecordsList()).isEmpty();

        LocalDateTime time = at(9, 0);
        addOutput(pid, deptId, "temperature", 36.5f, time);
        assertThat(pageRecords(request).getGroupRecordsList()).isEmpty();
        long id = addOutput(pid, deptId, FIXED_OUTPUT, 0, time);
        assertFixedPageOutput(request, output.getId(), tuple(iso(time), 0f), tuple("", 0f));
        assertHourlyOutput(pid, at(8, 0), at(16, 0), tuple(time, 0f));
        assertDailyOutput(pid, DAY, 0);

        // 删掉唯一一条出量后，旧合计和同刻的普通观察都不能生成虚拟零合计。
        DeletePatientMonitoringRecordReq delete =
            DeletePatientMonitoringRecordReq.newBuilder().setId(id).build();
        assertThat(webApi.deletePatientMonitoringRecord(ProtoUtils.protoToJson(delete))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        GetPatientMonitoringRecordsResp empty = pageRecords(request);
        assertThat(empty.getGroupRecordsList()).isEmpty();
        assertThat(ProtoUtils.protoToJson(empty)).doesNotContain("groupRecords");
        assertThat(pageOutputGroup(request)).isEqualTo(output);
        assertThat(records.findByPidAndIsDeletedFalse(pid))
            .extracting(PatientMonitoringRecord::getMonitoringParamCode)
            .containsExactly("temperature");
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isEmpty();

        GetNursingRecordShortcuts2Req shortcuts = GetNursingRecordShortcuts2Req.newBuilder()
            .setPid(pid).setShiftStartIso8601(iso(at(8, 0))).build();
        GetNursingRecordShortcuts2Resp response =
            webApi.getNursingRecordShortcuts2(ProtoUtils.protoToJson(shortcuts));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(response.getBalanceList()).isEmpty();
    }

    @Test
    void pageHidesTubeRemovedBeforeClinicalDayWithoutDroppingItsStoredOutput() {
        long pid = seedPatient(DEPT_ID, 607L);
        saveStatsShift(DEPT_ID, DAY, 7);
        int tubeTypeId = seedDrainageType();
        String tubeCode = DrainageParamCode.getMonitoringParamCode(
            config.getTube().getDrainageTubeType(), TUBE_NAME);
        String colorCode = tubeCode + "_color";

        // 只配置科室引流管类型时，主项和明细都不属于患者统计组。
        assertThat(balanceSnapshots(pid)).allSatisfy(day ->
            assertThat(day.getCoveredParamCodesList()).contains(FIXED_OUTPUT)
                .doesNotContain(tubeCode, colorCode));

        // 不写监护记录，仅登记插拔管。已存快照也要补查 07:00 起算的拔管日。
        seedRemovedTube(pid, tubeTypeId);
        List<BalanceDaySnapshotPB> after = balanceSnapshots(pid);
        assertThat(after.getFirst().getCoveredParamCodesList()).contains(tubeCode, colorCode);
        assertThat(after.getFirst().getRecordList()).isEmpty();
        assertThat(after.getLast().getCoveredParamCodesList()).doesNotContain(tubeCode, colorCode);

        // 管道行不出现在页面，07:20 的量和 09:00 的补录仍计入日统计。
        long drainage = addOutput(pid, tubeCode, 20, at(7, 20));
        long color = addValue(pid, DEPT_ID, colorCode,
            GenericValuePB.newBuilder().setStrVal("血色").build(), at(7, 20));
        long late = addOutput(pid, tubeCode, 80, at(9, 0));
        long morning = addOutput(pid, FIXED_OUTPUT, 40, at(9, 0));
        long night = addOutput(pid, FIXED_OUTPUT, 30, at(23, 0));

        GetPatientMonitoringGroupsReq request = balanceQuery(pid, 7, 16);
        RecordQueryContext context = new RecordQueryContext(
            pid, DEPT_ID, "admin", RecordQueryContext.MEDICATION_ONLY);
        RecordTimeRange range = new RecordTimeRange(at(7, 0), at(16, 0));
        BalanceQuery query = new BalanceQuery(context, range, List.of());
        assertThat(outputGroup(metadata.loadBalanceGroups(query, range).displayGroups())
            .getParamList()).extracting(MonitoringParamPB::getCode).contains(tubeCode);
        MonitoringGroupBetaPB pageGroup = pageOutputGroup(request);
        assertThat(pageGroup.getParamList()).extracting(MonitoringParamPB::getCode)
            .contains(FIXED_OUTPUT).doesNotContain(tubeCode);

        assertDisplayedOutput(balanceQuery(pid, 8, 16), pageGroup.getId(), tubeCode, 40);
        assertStoredOutput(pid);
        assertDisplayedOutput(balanceQuery(pid, 22, 8), pageGroup.getId(), tubeCode, 30);
        assertStoredOutput(pid);

        List<BalanceDaySnapshotPB> stored = balanceSnapshots(pid);
        List<MonitoringRecordFactPB> facts = stored.getFirst().getRecordList();
        assertThat(facts).extracting(MonitoringRecordFactPB::getRecordId)
            .containsExactlyInAnyOrder(drainage, color, late, morning, night);
        assertThat(facts).filteredOn(r -> r.getParamCode().equals(colorCode))
            .singleElement().satisfies(r -> assertThat(r.getRecordedValue().getValue().getStrVal())
                .isEqualTo("血色"));
        assertThat(stored.getLast().getCoveredParamCodesList()).doesNotContain(tubeCode, colorCode);
        assertThat(stored.getLast().getRecordList()).isEmpty();

        lockExecutor.execute(List.of(LockKeys.deptSystemSettings(
            DEPT_ID, SettingsStore.GET_DEPT_MONITORING_SETTINGS)), () -> {
                settingsStore.saveDeptMonitoringSettingsPB(DEPT_ID,
                    DeptMonitoringSettingsPB.newBuilder()
                        .setHeadCustomTimePointGraceMinutes(40).build(), "admin");
                return null;
            });
        assertThat(pageOutputGroup(balanceQuery(pid, 8, 16)).getParamList())
            .extracting(MonitoringParamPB::getCode).contains(tubeCode);
    }

    @Test
    void pageRecomputesBothOverlappingDaysAndKeepsTheAdjacentDayUnchanged() {
        String deptId = "page-balance-overlap";
        LocalDate previousDay = DAY.minusDays(1);
        LocalDate nextDay = DAY.plusDays(1);
        long pid = seedPatient(deptId, 610L);
        saveStatsShift(deptId, previousDay, 8);
        saveStatsShift(deptId, DAY, 6);

        LocalDateTime previousStart = at(previousDay, 8, 0);
        LocalDateTime beforeOverlap = at(5, 59);
        LocalDateTime overlapStart = at(6, 0);
        LocalDateTime duringOverlap = at(7, 0);
        LocalDateTime overlapEnd = at(8, 0);
        LocalDateTime beforeNextDay = at(nextDay, 5, 59);
        LocalDateTime nextStart = at(nextDay, 6, 0);
        addOutput(pid, deptId, FIXED_OUTPUT, 10, previousStart);
        addOutput(pid, deptId, FIXED_OUTPUT, 20, beforeOverlap);
        addOutput(pid, deptId, FIXED_OUTPUT, 30, overlapStart);
        addOutput(pid, deptId, FIXED_OUTPUT, 40, duringOverlap);
        addOutput(pid, deptId, FIXED_OUTPUT, 50, overlapEnd);
        addOutput(pid, deptId, FIXED_OUTPUT, 60, beforeNextDay);
        addOutput(pid, deptId, FIXED_OUTPUT, 70, nextStart);
        assertFixedPageOutput(pid, deptId, nextStart, at(nextDay, 7, 0),
            tuple(iso(nextStart), 70f), tuple("", 70f));
        long nextTotalId = assertDailyOutput(pid, nextDay, 70);
        LocalDateTime nextNewOutput = at(nextDay, 9, 0);
        addOutput(pid, deptId, FIXED_OUTPUT, 7, nextNewOutput);

        assertFixedPageOutput(pid, deptId, overlapStart, overlapEnd,
            tuple(iso(overlapStart), 30f), tuple(iso(duringOverlap), 40f), tuple("", 70f));
        assertHourlyOutput(pid, previousStart, nextStart, tuple(previousStart, 10f),
            tuple(beforeOverlap, 20f), tuple(overlapStart, 30f), tuple(duringOverlap, 40f),
            tuple(overlapEnd, 50f), tuple(beforeNextDay, 60f));
        long overlapHourlyId = hourlyOutputAt(pid, overlapStart).orElseThrow().getId();
        assertDailyOutput(pid, previousDay, 100);
        long cutoverTotalId = assertDailyOutput(pid, DAY, 180);
        assertThat(hourlyOutputAt(pid, nextNewOutput)).isEmpty();
        assertThat(assertDailyOutput(pid, nextDay, 70)).isEqualTo(nextTotalId);

        // 查询在当日切点结束时，不重算当日新录的出量。
        LocalDateTime afterOverlap = at(11, 0);
        addOutput(pid, deptId, FIXED_OUTPUT, 5, afterOverlap);
        assertFixedPageOutput(pid, deptId, at(5, 0), overlapStart,
            tuple(iso(beforeOverlap), 20f), tuple("", 20f));
        assertThat(hourlyOutputAt(pid, overlapStart).orElseThrow().getId())
            .isEqualTo(overlapHourlyId);
        assertThat(hourlyOutputAt(pid, afterOverlap)).isEmpty();
        assertThat(assertDailyOutput(pid, DAY, 180)).isEqualTo(cutoverTotalId);
    }

    @Test
    void pageReturnsGapRecordsAndWritesHourlyWithoutRecomputingEitherDay() {
        String deptId = "page-balance-gap";
        LocalDate previousDay = DAY.minusDays(1);
        long pid = seedPatient(deptId, 611L);
        saveStatsShift(deptId, previousDay, 8);
        saveStatsShift(deptId, DAY, 10);

        LocalDateTime previousOutput = at(previousDay, 9, 0);
        LocalDateTime gapStart = at(8, 0);
        LocalDateTime gapOutput = at(9, 0);
        LocalDateTime gapEnd = at(10, 0);
        addOutput(pid, deptId, FIXED_OUTPUT, 11, previousOutput);
        addOutput(pid, deptId, FIXED_OUTPUT, 40, gapEnd);
        assertFixedPageOutput(pid, deptId, at(previousDay, 8, 0), at(previousDay, 10, 0),
            tuple(iso(previousOutput), 11f), tuple("", 11f));
        assertFixedPageOutput(pid, deptId, gapEnd, at(11, 0),
            tuple(iso(gapEnd), 40f), tuple("", 40f));
        long previousTotalId = assertDailyOutput(pid, previousDay, 11);
        long cutoverTotalId = assertDailyOutput(pid, DAY, 40);

        // 两侧追加记录后，空档查询不能顺带改写相邻统计日。
        LocalDateTime previousNewOutput = at(previousDay, 12, 0);
        LocalDateTime cutoverNewOutput = at(11, 0);
        addOutput(pid, deptId, FIXED_OUTPUT, 12, previousNewOutput);
        addOutput(pid, deptId, FIXED_OUTPUT, 41, cutoverNewOutput);
        addOutput(pid, deptId, FIXED_OUTPUT, 20, gapStart);
        addOutput(pid, deptId, FIXED_OUTPUT, 30, gapOutput);

        assertFixedPageOutput(pid, deptId, gapStart, gapEnd,
            tuple(iso(gapStart), 20f), tuple(iso(gapOutput), 30f), tuple("", 50f));
        assertHourlyOutput(pid, gapStart, gapEnd, tuple(gapStart, 20f), tuple(gapOutput, 30f));
        assertThat(hourlyOutputAt(pid, previousNewOutput)).isEmpty();
        assertThat(hourlyOutputAt(pid, cutoverNewOutput)).isEmpty();
        assertThat(assertDailyOutput(pid, previousDay, 11)).isEqualTo(previousTotalId);
        assertThat(assertDailyOutput(pid, DAY, 40)).isEqualTo(cutoverTotalId);
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 10})
    void switchesFromPreviousNightToMorningAndAllDayAfterStatsCutover(int cutoverHour) {
        String deptId = "page-balance-shift-switch-" + cutoverHour;
        LocalDate previousDay = DAY.minusDays(1);
        LocalDate nextDay = DAY.plusDays(1);
        long pid = seedPatient(deptId, 620L + cutoverHour);
        saveStatsShift(deptId, previousDay, 8);
        saveStatsShift(deptId, DAY, cutoverHour);

        LocalDateTime atPreviousNight = at(previousDay, 23, 0);
        LocalDateTime atNextMorning = at(nextDay, 7, 0);
        addOutput(pid, deptId, FIXED_OUTPUT, 20, atPreviousNight);
        addOutput(pid, deptId, FIXED_OUTPUT, 30, at(6, 0));
        addOutput(pid, deptId, FIXED_OUTPUT, 40, at(7, 0));
        addOutput(pid, deptId, FIXED_OUTPUT, 50, at(8, 0));
        addOutput(pid, deptId, FIXED_OUTPUT, 60, at(9, 0));
        addOutput(pid, deptId, FIXED_OUTPUT, 70, at(10, 0));
        addOutput(pid, deptId, FIXED_OUTPUT, 80, at(16, 0));
        addOutput(pid, deptId, FIXED_OUTPUT, 90, atNextMorning);
        addOutput(pid, deptId, FIXED_OUTPUT, 100, at(nextDay, 8, 0));

        // 页面按所选日期的全天请求行配置，按所选班次请求记录。
        int nightGroupId = pageOutputGroup(
            balanceQuery(pid, deptId, at(previousDay, 8, 0), at(8, 0))).getId();
        assertFixedPageOutput(balanceQuery(pid, deptId, at(previousDay, 22, 0), at(8, 0)),
            nightGroupId, tuple(iso(atPreviousNight), 20f), tuple(iso(at(6, 0)), 30f),
            tuple(iso(at(7, 0)), 40f), tuple("", 90f));
        long previousDailyId = assertDailyOutput(pid, previousDay, 90);

        GetPatientMonitoringGroupsReq dayLayout =
            balanceQuery(pid, deptId, at(8, 0), at(nextDay, 8, 0));
        int dayGroupId = pageOutputGroup(dayLayout).getId();
        assertFixedPageOutput(balanceQuery(pid, deptId, at(8, 0), at(16, 0)), dayGroupId,
            tuple(iso(at(8, 0)), 50f), tuple(iso(at(9, 0)), 60f), tuple(iso(at(10, 0)), 70f),
            tuple("", 180f));
        float cutoverTotal = cutoverHour == 6 ? 330 : 340;
        long cutoverDailyId = assertDailyOutput(pid, DAY, cutoverTotal);

        assertFixedPageOutput(dayLayout, dayGroupId, tuple(iso(at(8, 0)), 50f),
            tuple(iso(at(9, 0)), 60f), tuple(iso(at(10, 0)), 70f), tuple(iso(at(16, 0)), 80f),
            tuple(iso(atNextMorning), 90f), tuple("", 350f));
        assertHourlyOutput(pid, at(8, 0), at(10, 0), tuple(at(8, 0), 50f),
            tuple(at(9, 0), 60f));
        assertThat(assertDailyOutput(pid, previousDay, 90)).isEqualTo(previousDailyId);
        assertThat(assertDailyOutput(pid, DAY, cutoverTotal)).isEqualTo(cutoverDailyId);
    }

    private long seedPatient(String deptId, long patientId) {
        return seedPatient(deptId, patientId, at(DAY.minusDays(1), 0, 0));
    }

    private long seedPatient(String deptId, long patientId, LocalDateTime admissionTime) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        departments.save(new RbacDepartment(deptId, deptId));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(deptId)), () -> {
            deptMonMetaService.initDept(deptId);
            return null;
        });
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            patientId, PatientEnums.ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(admissionTime);
        return patients.save(patient).getId();
    }

    private void saveStatsShift(String deptId, LocalDate day, int startHour) {
        LocalDateTime effectiveTime = at(day, 0, 0);
        shifts.save(BalanceStatsShift.builder().deptId(deptId)
            .startHour(startHour).monStartHour(startHour).effectiveTime(effectiveTime)
            .isDeleted(false).modifiedAt(effectiveTime).build());
    }

    private List<BalanceDaySnapshotPB> balanceSnapshots(long pid) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result =
            snapshots.get(pid, List.of(DAY, DAY.plusDays(1)), false);
        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(result.getSecond()).extracting(PatientSnapshotPB::getStatisticsDate)
            .containsExactly(DAY.toString(), DAY.plusDays(1).toString());
        assertThat(result.getSecond()).allSatisfy(snapshot -> {
            assertThat(snapshot.hasBalance()).isTrue();
            assertThat(snapshot.getBalanceSaIso8601()).isNotEmpty();
        });
        assertThat(result.getSecond().getFirst().getBalanceStartIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithSeconds(at(7, 0), "UTC"));
        return result.getSecond().stream().map(PatientSnapshotPB::getBalance).toList();
    }

    private int seedDrainageType() {
        String drainageType = config.getTube().getDrainageTubeType();
        AddTubeTypeReq addType = AddTubeTypeReq.newBuilder().setDepartmentId(DEPT_ID)
            .setTubeType(TubeTypePB.newBuilder().setType(drainageType).setName(TUBE_NAME)
                .setDisplayOrder(1))
            .build();
        AddTubeTypeResp type = tubeService.addTubeType(ProtoUtils.protoToJson(addType));
        assertThat(type.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return type.getAddedTubeTypeId();
    }

    private void seedRemovedTube(long pid, int tubeTypeId) {
        NewPatientTubeReq insert = NewPatientTubeReq.newBuilder().setPid(pid)
            .setTubeTypeId(tubeTypeId).setTubeName(TUBE_NAME)
            .setInsertedAtIso8601(iso(at(6, 0)))
            .build();
        NewPatientTubeResp tube = patientTubeService.newPatientTube(ProtoUtils.protoToJson(insert));
        assertThat(tube.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        RemovePatientTubeReq remove = RemovePatientTubeReq.newBuilder()
            .setPatientTubeRecordId(tube.getId()).setRemovedAtIso8601(iso(at(7, 20))).build();
        assertThat(patientTubeService.removePatientTube(ProtoUtils.protoToJson(remove))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private long addOutput(long pid, String code, float value, LocalDateTime utc) {
        return addOutput(pid, DEPT_ID, code, value, utc);
    }

    private long addOutput(long pid, String deptId, String code, float value, LocalDateTime utc) {
        return addValue(pid, deptId, code, GenericValuePB.newBuilder().setFloatVal(value).build(),
            utc);
    }

    private long addValue(
        long pid, String deptId, String code, GenericValuePB value, LocalDateTime utc
    ) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(deptId).setParamCode(code).setRecordedAtIso8601(iso(utc))
            .setValue(value).build();
        AddPatientMonitoringRecordResp response =
            webApi.addPatientMonitoringRecord(ProtoUtils.protoToJson(request));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response.getId();
    }

    private MonitoringGroupBetaPB pageOutputGroup(GetPatientMonitoringGroupsReq query) {
        GetPatientMonitoringGroupsResp response =
            webApi.getPatientMonitoringGroups(ProtoUtils.protoToJson(query));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return outputGroup(response.getMonitoringGroupList());
    }

    private MonitoringGroupBetaPB outputGroup(List<MonitoringGroupBetaPB> groups) {
        return groups.stream()
            .filter(group -> group.getBalanceRole() == MonEnums.BALANCE_TYPE_OUT)
            .findFirst().orElseThrow();
    }

    private void assertDisplayedOutput(
        GetPatientMonitoringGroupsReq request, int groupId, String tubeCode, float total
    ) {
        List<MonitoringCodeRecordsPB> output = pageOutput(request, groupId);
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

    private void assertFixedPageOutput(
        long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc, Tuple... expected
    ) {
        GetPatientMonitoringGroupsReq request = balanceQuery(pid, deptId, startUtc, endUtc);
        int groupId = pageOutputGroup(request).getId();
        assertFixedPageOutput(request, groupId, expected);
    }

    private void assertFixedPageOutput(
        GetPatientMonitoringGroupsReq request, int groupId, Tuple... expected
    ) {
        MonitoringCodeRecordsPB row = pageOutput(request, groupId).stream()
            .filter(record -> record.getParamCode().equals(FIXED_OUTPUT))
            .findFirst().orElseThrow();
        assertThat(row.getRecordValueList()).extracting(MonitoringRecordValPB::getRecordedAtIso8601,
            record -> record.getValue().getFloatVal()).containsExactly(expected);
    }

    private List<MonitoringCodeRecordsPB> pageOutput(
        GetPatientMonitoringGroupsReq request, int groupId
    ) {
        return pageRecords(request).getGroupRecordsList().stream()
            .filter(group -> group.getDeptMonitoringGroupId() == groupId)
            .findFirst().orElseThrow().getCodeRecordsList();
    }

    private GetPatientMonitoringRecordsResp pageRecords(GetPatientMonitoringGroupsReq request) {
        GetPatientMonitoringRecordsReq records = GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(request.getPid()).setDeptId(request.getDeptId())
            .setGroupType(request.getGroupType())
            .setQueryStartIso8601(request.getQueryStartIso8601())
            .setQueryEndIso8601(request.getQueryEndIso8601())
            .setPreparation(MonitoringRecordPreparationPB.newBuilder()
                .setSyncDeviceData(false).setSyncMedicationIntake(true))
            .build();
        GetPatientMonitoringRecordsResp response =
            webApi.getPatientMonitoringRecords(ProtoUtils.protoToJson(records));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response;
    }

    private void assertStoredOutput(long pid) {
        assertHourlyOutput(pid, at(7, 0), at(DAY.plusDays(1), 7, 0),
            tuple(at(7, 20), 20f), tuple(at(9, 0), 120f), tuple(at(23, 0), 30f));
        assertDailyOutput(pid, DAY, 170);
    }

    private void assertHourlyOutput(
        long pid, LocalDateTime startUtc, LocalDateTime endUtc, Tuple... expected
    ) {
        List<PatientMonitoringRecord> hourly = records.findByPidAndParamCodeAndEffectiveTimeRange(
            pid, MonEnums.NET_HOURLY_OUT_CODE, startUtc, endUtc);
        assertThat(hourly).extracting(PatientMonitoringRecord::getEffectiveTime,
            record -> ProtoUtils.decodeMonitoringValue(record.getParamValue())
                .getValue().getFloatVal()).containsExactlyInAnyOrder(expected);
    }

    private Optional<PatientMonitoringRecord> hourlyOutputAt(long pid, LocalDateTime utc) {
        return records.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.NET_HOURLY_OUT_CODE, utc);
    }

    private long assertDailyOutput(long pid, LocalDate date, float total) {
        PatientMonitoringRecordStatsDaily day = dailyStats
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(date, 0, 0)).orElseThrow();
        assertThat(ProtoUtils.decodeGenericValue(day.getParamValue()).getFloatVal())
            .isEqualTo(total);
        return day.getId();
    }

    private GetPatientMonitoringGroupsReq balanceQuery(long pid, int startHour, int endHour) {
        LocalDateTime endUtc = at(endHour, 0);
        if (endHour <= startHour) endUtc = at(DAY.plusDays(1), endHour, 0);
        return balanceQuery(pid, DEPT_ID, at(startHour, 0), endUtc);
    }

    private GetPatientMonitoringGroupsReq balanceQuery(
        long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return GetPatientMonitoringGroupsReq.newBuilder().setPid(pid)
            .setDeptId(deptId).setGroupType(MonEnums.GROUP_TYPE_BALANCE)
            .setQueryStartIso8601(iso(startUtc)).setQueryEndIso8601(iso(endUtc))
            .build();
    }

    private LocalDateTime at(int hour, int minute) {
        return at(DAY, hour, minute);
    }

    private LocalDateTime at(LocalDate date, int hour, int minute) {
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, minute), config.getZoneId());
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
    @Autowired private SnapshotService snapshots;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
}
