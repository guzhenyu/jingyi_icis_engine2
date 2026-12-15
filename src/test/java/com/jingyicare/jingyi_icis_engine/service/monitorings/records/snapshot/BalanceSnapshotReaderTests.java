package com.jingyicare.jingyi_icis_engine.service.monitorings.records.snapshot;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 在业务事务外调用，核对真实日快照、跨窗补读和只读计算结果。 */
class BalanceSnapshotReaderTests extends TestsBase {
    @BeforeEach
    void preparePatient() {
        departments.save(new RbacDepartment(DEPT, DEPT));
        locks.execute(List.of(LockKeys.deptMonitoringGroup(DEPT)), () -> {
            metadata.initDept(DEPT);
            return null;
        });
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            29383L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT);
        patient.setId(null);
        patient.setAdmissionTime(at(DAY.minusDays(1), 0));
        patient.setDischargeTime(null);
        pid = patients.save(patient).getId();
        groups = deptReader.listDeptMonitoringGroups(
            DEPT, MonEnums.GROUP_TYPE_BALANCE, List.of(), false);
        shift(DAY.minusDays(1), 8);
        jdbc.update("""
            INSERT INTO administration_routes
                (dept_id, code, name, is_continuous, group_id, intake_type_id, is_valid)
            VALUES (?, 'balance-pump', '静脉泵入', TRUE, ?, 1, TRUE)
            """, DEPT, ADMINISTRATION_ROUTE_GROUP_INFUSION_PUMP);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_monitoring_record_stats_daily WHERE pid = ?", pid);
        jdbc.update("""
            DELETE FROM medication_execution_record_stats WHERE exe_record_id IN
            (SELECT id FROM medication_execution_records WHERE patient_id = ?)
            """, pid);
        jdbc.update("""
            DELETE FROM medication_execution_actions WHERE medication_execution_record_id IN
            (SELECT id FROM medication_execution_records WHERE patient_id = ?)
            """, pid);
        jdbc.update("DELETE FROM medication_execution_records WHERE patient_id = ?", pid);
        jdbc.update("DELETE FROM medication_order_groups WHERE patient_id = ?", pid);
        jdbc.update("DELETE FROM administration_routes WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ? AND function_id = ?",
            DEPT, SettingsStore.GET_MEDICAL_ORDER_SETTINGS);
        patients.deleteById(pid);
    }

    @Test
    void usesOneMedicationSourceAndAdvancesOnlyTheRunningSnapshot() {
        LocalDateTime hour = at(DAY, 10);
        PatientMonitoringRecord manual = save(MANUAL, "", hour, 5);
        PatientMonitoringRecord stored = save(INFUSION, "medication", hour, 11);
        pump(hour, 60);
        pump(hour.plusMinutes(1), 120, "另一个药液");
        MedOrderGroupSettingsPB initial = settings.getMedOrderGroupSettingsPB(DEPT);
        settings.saveMedOrderGroupSettingsPB(DEPT, initial.toBuilder()
            .addMedicationNamesExcludedFromBalanceIn("另一个药液").build(), "admin");

        BalanceQuery sync = query(hour, hour.plusHours(1), true);
        BalanceCalculationInput first = read(sync, hour.plusMinutes(20));
        assertThat(intakeMl(first)).isEqualTo(25);
        assertThat(first.recordsByCode().get(MANUAL))
            .extracting(MonitoringRecordFact::recordId).containsExactly(manual.getId());
        // 执行快照保留两笔实际量，被排除的执行只在计入阶段过滤。
        assertThat(snapshot(DAY).getMedicationExecutionsList()).hasSize(2);
        assertThat(intakeMl(read(sync, hour.plusMinutes(30))))
            .isEqualTo(35);

        // 取消排除后，同一截止时间下复用原始执行快照，第二笔 29 分钟的 58 ml 重新计入。
        PatientSnapshotPB saved = snapshot(DAY);
        settings.saveMedOrderGroupSettingsPB(DEPT, initial, "admin");
        assertThat(intakeMl(read(sync, hour.plusMinutes(30)))).isEqualTo(93);
        assertThat(snapshot(DAY).getMedicationExecutionsList())
            .isEqualTo(saved.getMedicationExecutionsList());

        BalanceQuery noSync = query(hour, hour.plusHours(1), false);
        BalanceCalculationInput previous = read(noSync, hour.plusMinutes(35));
        assertThat(intakeMl(previous)).isEqualTo(16);
        assertThat(previous.recordsByCode().get(INFUSION))
            .extracting(MonitoringRecordFact::recordId).containsExactly(stored.getId());
        assertThat(records.findByPidAndIsDeletedFalse(pid))
            .containsExactlyInAnyOrder(manual, stored);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM patient_monitoring_record_stats_daily WHERE pid = ?",
            Long.class, pid)).isZero();
    }

    @Test
    void invalidCachedHourFailsInsteadOfCountingZeroAndRollsBackTheOtherDay() {
        LocalDateTime hour = at(DAY, 10);
        LocalDateTime cutoff = hour.plusMinutes(20);
        pump(hour, 60);
        read(query(hour, hour.plusHours(1), true), cutoff);
        PatientSnapshotPB.Builder invalid = snapshot(DAY).toBuilder();
        invalid.getMedicationExecutionsBuilder(0).getHourlyIntakeBuilder()
            .getHourBuilder(0).clearIntakeMl();
        jdbc.update("""
            UPDATE patient_snapshots SET payload = ? WHERE pid = ? AND statistics_date = ?
            """,
            ProtoUtils.encodePatientSnapshot(invalid.build()), pid, DAY);
        BalanceQuery both = query(hour, hour.plusDays(1), true);
        assertThat(both.statsDays()).hasSize(2);
        assertThatThrownBy(() -> read(both, cutoff)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("无效的用药小时明细");
        assertThat(snapshots.findByPidAndStatisticsDateIn(pid, List.of(DAY.plusDays(1))))
            .isEmpty();
        assertThat(snapshot(DAY)).isEqualTo(invalid.build());
    }

    @Test
    void preservesStoredAndReplayedHoursForTheSameCompletedExecution() {
        LocalDateTime hour = at(DAY, 10);
        long id = pump(hour, 60);
        LocalDateTime end = hour.plusMinutes(20);
        jdbc.update("UPDATE medication_execution_records SET end_time = ? WHERE id = ?", end, id);
        jdbc.update("""
            INSERT INTO medication_execution_actions
                (medication_execution_record_id, create_account_id, created_at, action_type,
                 administration_rate, is_deleted)
            VALUES (?, 'admin', ?, ?, 0, FALSE)
            """, id, end, ACTION_TYPE_COMPLETE);
        jdbc.update("""
            INSERT INTO medication_execution_record_stats
                (group_id, exe_record_id, stats_time, consumed_ml, is_final)
            SELECT medication_order_group_id, id, ?, 18, TRUE
            FROM medication_execution_records WHERE id = ?
            """, hour, id);
        BalanceQuery query = query(hour, hour.plusHours(1), true);
        BalanceSnapshotReader.Result result = readResult(query, end.plusHours(1));
        assertThat(result.medicationHours()).singleElement().satisfies(detail -> {
            assertThat(detail.decision()).isEqualTo(BalanceMedicationReader.Decision.INCLUDED);
            assertThat(detail.hour()).isEqualTo(new MedicationIntakeProjection.Hour(
                id, "balance-pump", INFUSION, hour, 20,
                MedicationIntakeProjection.Source.SNAPSHOT));
        });
        List<MedicationIntakeProjection.Hour> realtime = locks.execute(
            List.of(LockKeys.medicationOrderGroup(pid)),
            () -> intakeService.readHours(pid, DEPT, query.readRange(), result.cutoffUtc()));
        assertThat(realtime).containsExactly(new MedicationIntakeProjection.Hour(
            id, "balance-pump", INFUSION, hour, 18, MedicationIntakeProjection.Source.STORED_STAT));
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @Test
    void overlappingDaysCountEachFactAndExecutionHourOnceButBothDailyTotalsIncludeIt() {
        LocalDate tomorrow = DAY.plusDays(1);
        shift(tomorrow, 6);
        LocalDateTime hour = at(tomorrow, 7);
        PatientMonitoringRecord manual = save(MANUAL, "", hour, 5);
        pump(hour, 60);
        pump(hour.plusMinutes(10), 60);
        BalanceQuery request = query(hour, hour.plusHours(1), true);
        assertThat(request.statsDays()).hasSize(2);
        BalanceCalculationInput input = read(request, hour.plusMinutes(20));
        assertThat(input.recordsByCode().get(MANUAL))
            .extracting(MonitoringRecordFact::recordId).containsExactly(manual.getId());
        assertThat(input.recordsByCode().get(INFUSION)).hasSize(1);
        assertThat(intakeMl(input)).isEqualTo(35);
        for (StatsDayWindow day : request.statsDays()) {
            RecordTimeRange range = new RecordTimeRange(day.balanceStartUtc(), day.balanceEndUtc());
            assertThat(intakeMl(input.forDisplay(range, groups))).isEqualTo(35);
        }
        for (LocalDate day : List.of(DAY, tomorrow)) {
            assertThat(snapshot(day).getMedicationExecutionsList()).hasSize(2);
        }
    }

    @Test
    void gapBetweenDaysReadsSourceFactsAndMedicationWithoutAssigningThemToEitherDay() {
        LocalDate tomorrow = DAY.plusDays(1);
        shift(tomorrow, 10);
        LocalDateTime hour = at(tomorrow, 9);
        save(MANUAL, "", hour, 5);
        pump(hour, 60);
        BalanceQuery request = query(hour.minusHours(2), hour.plusHours(2), true);
        assertThat(request.statsDays()).hasSize(2);
        BalanceCalculationInput input = read(request, hour.plusMinutes(20));
        assertThat(intakeMl(input)).isEqualTo(25);
        assertThat(input.recordsByCode().get(INFUSION))
            .extracting(MonitoringRecordFact::effectiveTime).containsExactly(hour);
        for (LocalDate day : List.of(DAY, tomorrow)) {
            assertThat(snapshot(day).getBalance().getRecordList()).isEmpty();
            assertThat(snapshot(day).getMedicationExecutionsList()).isEmpty();
        }
    }

    @Test
    void requestInsideGapReadsWholeMedicationBucketUpToCutoffRatherThanQueryEnd() {
        LocalDate tomorrow = DAY.plusDays(1);
        shift(tomorrow, 10);
        LocalDateTime hour = at(tomorrow, 9);
        pump(hour, 60);
        BalanceQuery request = query(hour.minusMinutes(30), hour.plusMinutes(15), true);
        assertThat(request.statsDays()).isEmpty();
        // 整点实记按桶起点归属。09:00 在查询范围内，应取截至 09:20 的整桶值。
        BalanceCalculationInput input = read(request, hour.plusMinutes(20));
        assertThat(intakeMl(input)).isEqualTo(20);
        assertThat(input.recordsByCode().get(INFUSION))
            .extracting(MonitoringRecordFact::effectiveTime).containsExactly(hour);
    }

    @Test
    void gapAndStoredMedicationRespectSubMicrosecondRequestBounds() {
        LocalDate tomorrow = DAY.plusDays(1);
        shift(tomorrow, 10);
        LocalDateTime start = at(tomorrow, 8);
        LocalDateTime end = start.plusHours(1);
        save(MANUAL, "", start, 3);
        save(INFUSION, "medication", start, 4);
        save(MANUAL, "", end, 5);
        save(INFUSION, "medication", end, 6);
        BalanceQuery query = query(start.plusNanos(1), end.plusNanos(1), false);
        BalanceSnapshotReader.Result result = readResult(query, end.plusHours(1));
        assertThat(result.hasGap()).isTrue();
        assertThat(result.reloadedCodes()).contains(MANUAL, INFUSION);
        assertThat(result.medicationHours()).isEmpty();
        assertThat(intakeMl(result.input())).isEqualTo(11);
    }

    @Test
    void changedDayWindowRejectsStaleQueryBeforeWritingSnapshots() {
        LocalDateTime hour = at(DAY, 10);
        BalanceQuery stale = query(hour, hour.plusHours(1), true);
        shift(DAY, 9);
        assertThatThrownBy(() -> read(stale, hour.plusMinutes(20)))
            .isInstanceOf(IllegalStateException.class);
        assertThat(snapshots.findByPidAndStatisticsDateIn(pid, List.of(DAY))).isEmpty();
    }

    @Test
    void historicalManualIntakeAtTheExactHourTakesPrecedenceOverAutomaticMedication() {
        LocalDateTime hour = at(DAY, 10);
        PatientMonitoringRecord manual = save(INFUSION, "", hour, 7);
        pump(hour, 60);
        BalanceSnapshotReader.Result result = readResult(
            query(hour, hour.plusHours(1), true), hour.plusMinutes(20));
        assertThat(result.medicationHours()).singleElement().satisfies(detail ->
            assertThat(detail.decision()).isEqualTo(BalanceMedicationReader.Decision.OCCUPIED));
        BalanceCalculationInput input = result.input();
        assertThat(input.recordsByCode().get(INFUSION))
            .extracting(MonitoringRecordFact::recordId).containsExactly(manual.getId());
        assertThat(intakeMl(input)).isEqualTo(7);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).containsExactly(manual);
    }

    @Test
    void readsRequestedCodeMissingFromSnapshotWithoutChangingItsCoverage() {
        LocalDateTime hour = at(DAY, 10);
        String extra = "test_param2_in";
        PatientMonitoringRecord manual = save(extra, "", hour, 7);
        MonitoringParamPB param = deptReader.getMonitoringParam(DEPT, extra);
        groups = groups.stream().map(group -> group.getBalanceRole() == MonEnums.BALANCE_TYPE_IN
            ? group.toBuilder().addParam(param).build() : group).toList();
        BalanceCalculationInput input = read(
            query(hour, hour.plusHours(1), true), hour.plusMinutes(20));
        assertThat(input.recordsByCode().get(extra))
            .extracting(MonitoringRecordFact::recordId).containsExactly(manual.getId());
        assertThat(snapshot(DAY).getBalance().getCoveredParamCodesList()).doesNotContain(extra);
    }

    private BalanceQuery query(LocalDateTime start, LocalDateTime end, boolean sync) {
        RecordQueryContext context = new RecordQueryContext(pid, DEPT, "admin",
            MonitoringRecordPreparationPB.newBuilder().setSyncMedicationIntake(sync).build());
        return new BalanceQuery(context, new RecordTimeRange(start, end),
            windows.resolveBalanceWindowsOverlapping(DEPT, start, end));
    }

    private BalanceCalculationInput read(BalanceQuery query, LocalDateTime cutoff) {
        return readResult(query, cutoff).input();
    }

    private BalanceSnapshotReader.Result readResult(BalanceQuery query, LocalDateTime cutoff) {
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(cutoff);
            BalanceSnapshotReader.Result result = reader.read(
                query, PatientMonMetaService.BalanceGroups.shared(groups));
            assertThat(result.cutoffUtc()).isEqualTo(cutoff);
            assertThat(result.input().range()).isEqualTo(query.readRange());
            return result;
        }
    }

    private double intakeMl(BalanceCalculationInput input) {
        return mapper.toSummaries(BalanceStatsCalculator.aggregate(input), Map.of()).stream()
            .filter(group -> group.getBalanceRole() == MonEnums.BALANCE_TYPE_IN)
            .findFirst().orElseThrow().getSumMl();
    }

    private PatientSnapshotPB snapshot(LocalDate day) {
        return ProtoUtils.decodePatientSnapshot(
            snapshots.findByPidAndStatisticsDateIn(pid, List.of(day)).getFirst().getPayload());
    }

    private LocalDateTime at(LocalDate day, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(day.atTime(hour, 0), config.getZoneId());
    }

    private void shift(LocalDate day, int hour) {
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, ?, 8, ?, FALSE, ?)
            """, DEPT, hour, at(day, 0), at(day, 0));
    }

    private PatientMonitoringRecord save(String code, String source, LocalDateTime time, int ml) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(ml)).build();
        return records.save(PatientMonitoringRecord.builder().pid(pid).deptId(DEPT)
            .monitoringParamCode(code).source(source).effectiveTime(time)
            .paramValue(ProtoUtils.encodeMonitoringValue(value)).paramValueStr(Integer.toString(ml))
            .unit("ml").modifiedBy("admin").modifiedAt(time).build());
    }

    private long pump(LocalDateTime start, double rate) {
        return pump(start, rate, "测试药液");
    }

    private long pump(LocalDateTime start, double rate, String name) {
        MedicationDosageGroupPB dosage = MedicationDosageGroupPB.newBuilder()
            .addMd(MedicationDosagePB.newBuilder().setName(name).setIntakeVolMl(500))
            .build();
        long group = jdbc.queryForObject("""
            INSERT INTO medication_order_groups
                (patient_id, dept_id, his_patient_id, group_id, order_type, status, order_time,
                 order_validity, is_superseded, from_manual, medication_dosage_group,
                 order_duration_type, plan_time, freq_code, administration_route_code,
                 administration_route_name, created_at)
            VALUES (?, ?, 'his', 'balance-test', '', '', ?, 0, FALSE, FALSE, ?, 0, ?,
                    'once', 'balance-pump', '静脉泵入', ?) RETURNING id
            """, Long.class, pid, DEPT, start, ProtoUtils.encodeDosageGroup(dosage), start, start);
        long execution = jdbc.queryForObject("""
            INSERT INTO medication_execution_records
                (medication_order_group_id, his_order_group_id, patient_id, plan_time,
                 start_time, is_continuous, is_deleted, user_touched,
                 create_account_id, created_at)
            VALUES (?, 'balance-test', ?, ?, ?, TRUE, FALSE, TRUE, 'admin', ?) RETURNING id
            """, Long.class, group, pid, start, start, start);
        jdbc.update("""
            INSERT INTO medication_execution_actions
                (medication_execution_record_id, create_account_id, created_at, action_type,
                 administration_rate, is_deleted)
            VALUES (?, 'admin', ?, ?, ?, FALSE)
            """, execution, start, ACTION_TYPE_START, rate);
        return execution;
    }

    private static final String DEPT = "10046";
    private static final String MANUAL = "test_param1_in";
    private static final String INFUSION = "intravenous_intake";
    private static final LocalDate DAY = LocalDate.of(2025, 6, 10);

    @Autowired private Config config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    @Autowired private DeptMonMetaService metadata;
    @Autowired private DeptMonMetaReader deptReader;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientSnapshotRepository snapshots;
    @Autowired private StatsDayWindowResolver windows;
    @Autowired private BalanceSnapshotReader reader;
    @Autowired private BalanceRecordMapper mapper;
    @Autowired private MedicationIntakeService intakeService;
    @Autowired private SettingsStore settings;
    private long pid;
    private List<MonitoringGroupBetaPB> groups;
}
