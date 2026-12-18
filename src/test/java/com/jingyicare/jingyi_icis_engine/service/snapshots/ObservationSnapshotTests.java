package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringTimePointsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringTimePointsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdatePatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.PatientRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.snapshot.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 通过独立提交的业务入口检查源记录与患者快照的事务边界。 */
class ObservationSnapshotTests extends TestsBase {
    @BeforeEach
    void admit() {
        departments.save(new RbacDepartment(DEPT, DEPT));
        time = TimeUtils.getUtcFromLocalDateTime(DAY.atTime(12, 15), config.getZoneId());
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            29381L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT);
        patient.setId(null);
        patient.setAdmissionTime(midnight(DAY.minusDays(1)));
        patient.setDischargeTime(null);
        pid = patients.save(patient).getId();
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ? AND function_id = ?",
            DEPT, SettingsStore.GET_DEPT_MONITORING_SETTINGS);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_monitoring_time_points WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", pid);
        patients.deleteById(pid);
    }

    @Test
    void mismatchedDepartmentCannotCreateFactsOrTimePoints() {
        String iso = TimeUtils.toIso8601String(time, "UTC");
        AddPatientMonitoringRecordReq record = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId("99999").setParamCode("test_param5_in")
            .setValue(GenericValuePB.newBuilder().setFloatVal(50))
            .setRecordedAtIso8601(iso).build();
        AddPatientMonitoringTimePointsReq points = AddPatientMonitoringTimePointsReq.newBuilder()
            .setPid(pid).setDeptId("99999").addTimePointIso8601(iso).build();
        assertThat(writer.addRecord(record, "admin").getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_DEPT_MISMATCH_VALUE);
        assertThat(writer.addTimePoints(points, "admin").getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_DEPT_MISMATCH_VALUE);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM patient_monitoring_time_points WHERE pid = ?",
            Long.class, pid)).isZero();
        assertThat(snapshots.findByPidAndStatisticsDateIn(pid, List.of(DAY))).isEmpty();
    }

    @Test
    void editingAndDeletingLegacyRecordUseThePatientsDepartmentForInvalidation() {
        // 12:15 对该患者属于前一统计日。历史行所在科室使用默认早班切点。
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 13, 13, ?, FALSE, ?)
            """, DEPT, midnight(DAY.minusDays(2)), time);
        long id = add(time);
        jdbc.update("UPDATE patient_monitoring_records SET dept_id = '99999' WHERE id = ?", id);
        LocalDate yesterday = DAY.minusDays(1);
        assertThat(get(yesterday).getObservation().getRecord(0).getRecordId()).isEqualTo(id);

        update(id, 12);
        long replacement = get(yesterday).getObservation().getRecord(0).getRecordId();
        assertThat(writer.deleteRecord(replacement, "admin").getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(snapshots.findByPidAndStatisticsDateIn(pid, List.of(DAY))).isEmpty();
        assertThat(get(yesterday).getObservation().getRecordCount()).isZero();
    }

    @Test
    void hourlyTotalsAreReservedForTheStatisticsWriterAndExcludedFromObservation() {
        GenericValuePB value = GenericValuePB.newBuilder().setFloatVal(5).build();
        for (String code : List.of(MonEnums.NET_HOURLY_IN_CODE, MonEnums.NET_HOURLY_OUT_CODE)) {
            AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
                .setPid(pid).setDeptId(DEPT).setParamCode(code).setValue(value)
                .setRecordedAtIso8601(TimeUtils.toIso8601String(time, "UTC")).build();
            assertThat(writer.addRecord(request, "admin").getRt().getCode())
                .isEqualTo(StatusCode.MONITORING_TOTAL_READ_ONLY_VALUE);
            PatientMonitoringRecord row = PatientMonitoringRecord.builder().pid(pid).deptId(DEPT)
                .monitoringParamCode(code).effectiveTime(time).paramValue("derived")
                .source("").modifiedAt(time).modifiedBy("admin").build();
            locks.execute(MonitoringRecordLocks.observationWrite(pid), () -> {
                writer.saveDeviceRecords(pid, List.of(row.toBuilder().source("dev-1").build()));
                assertThat(writer.saveScoreRecord(10L, row)).isFalse();
                return null;
            });
            PatientMonitoringRecord saved = records.save(row);
            assertThat(writer.updateRecord(UpdatePatientMonitoringRecordReq.newBuilder()
                .setId(saved.getId()).setValue(value).build(), "admin").getRt().getCode())
                .isEqualTo(StatusCode.MONITORING_TOTAL_READ_ONLY_VALUE);
            assertThat(writer.deleteRecord(saved.getId(), "admin").getRt().getCode())
                .isEqualTo(StatusCode.MONITORING_TOTAL_READ_ONLY_VALUE);
        }
        assertThat(snapshots.findByPidAndStatisticsDateIn(pid, List.of(DAY))).isEmpty();
        assertThat(records.findByPidAndIsDeletedFalse(pid)).hasSize(2);
        assertThat(get(DAY).getObservation().getRecordCount()).isZero();
    }

    @Test
    void editingLinkedValueDetachesTheScoreAndProtectsTheManualReplacement() {
        long id = add(time);
        PatientMonitoringRecord original = records.findById(id).orElseThrow();
        original.setSource("score:71");
        original.setNote("原评分备注");
        original.setUnit(null);
        records.save(original);
        assertThat(get(DAY).getObservation().getRecord(0).getSource()).isEqualTo("score:71");
        PatientSnapshot before = stored();
        update(id, 50);
        assertThat(stored()).isEqualTo(before);
        assertThat(records.findByIdAndIsDeletedFalse(id)).isPresent();
        update(id, 42);
        PatientMonitoringRecord manual = records.findByPidAndIsDeletedFalse(pid).getFirst();
        assertThat(manual.getSource()).isEmpty();
        assertThat(manual.getNote()).isEmpty();
        assertThat(records.findById(id).orElseThrow().getSource()).isEqualTo("score:71");
        locks.execute(MonitoringRecordLocks.observationWrite(pid), () -> {
            assertThat(writer.deleteScoreRecord(71, pid, manual.getMonitoringParamCode(),
                time, "admin", time)).isFalse();
            assertThat(writer.saveScoreRecord(71, original.toBuilder().id(null).build())).isFalse();
            return null;
        });
        assertThat(get(DAY).getObservation().getRecord(0).getRecordId()).isEqualTo(manual.getId());
    }

    @Test
    void manualWritesRefreshOnlyChangedFactsAndPreserveSuccessfulEmptyResults() {
        LocalDateTime now = time.plusHours(1);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(now);
            PatientSnapshotPB empty = get(DAY);
            assertThat(empty.hasObservation()).isTrue();
            assertThat(empty.getObservationSaIso8601()).isNotBlank();
            assertThat(empty.getObservationLmaIso8601()).isEmpty();

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(1));
            long id = add(time);
            PatientSnapshotPB dirty = ProtoUtils.decodePatientSnapshot(stored().getPayload());
            assertThat(dirty.getObservationLmaIso8601()).isNotBlank();
            assertThat(dirty.getObservationSaIso8601()).isEqualTo(empty.getObservationSaIso8601());
            assertThat(dirty.getObservation().getRecordCount()).isZero();

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(2));
            PatientSnapshotPB first = get(DAY);
            assertThat(first.getObservationLmaIso8601())
                .isEqualTo(dirty.getObservationLmaIso8601());
            assertThat(first.getObservation().getRecordList()).singleElement().satisfies(fact -> {
                assertThat(fact.getRecordId()).isEqualTo(id);
                assertThat(fact.getRecordedValue().getValue().getFloatVal()).isEqualTo(50f);
                assertThat(fact.getSource()).isEmpty();
            });

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(3));
            update(id, 0);
            PatientSnapshotPB second = get(DAY);
            assertThat(second.getObservationLmaIso8601())
                .isNotEqualTo(first.getObservationLmaIso8601());
            assertThat(second.getObservation().getRecordCount()).isOne();
            MonitoringRecordFactPB zero = second.getObservation().getRecord(0);
            assertThat(zero.getRecordId()).isNotEqualTo(id);
            assertThat(zero.getRecordedValue().getValue().getFloatVal()).isZero();

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(4));
            assertThat(writer.deleteRecord(zero.getRecordId(), "admin").getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(5));
            PatientSnapshotPB cleared = get(DAY);
            assertThat(cleared.hasObservation()).isTrue();
            assertThat(cleared.getObservation().getRecordCount()).isZero();
            assertThat(cleared.getObservationSaIso8601())
                .isNotEqualTo(second.getObservationSaIso8601());
            assertThat(records.findByPidAndIsDeletedTrue(pid)).hasSize(2);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(6));
            assertThat(get(DAY)).isEqualTo(cleared);
        }
    }

    @Test
    void missingObservationAuditIsRebuiltForPrintingAndThenReused() {
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(time.plusHours(1));
            long id = add(time);
            clock.when(TimeUtils::getNowUtc).thenReturn(time.plusHours(2));
            PatientSnapshotPB.Builder legacy = get(DAY).toBuilder();
            legacy.getObservationBuilder().getRecordBuilder(0)
                .clearModifiedBy().clearModifiedAtIso8601();
            PatientSnapshot row = stored();
            row.setPayload(ProtoUtils.encodePatientSnapshot(legacy.build()));
            snapshots.save(row);

            clock.when(TimeUtils::getNowUtc).thenReturn(time.plusHours(3));
            PatientSnapshotPB refreshed = get(DAY);
            MonitoringRecordFactPB fact = refreshed.getObservation().getRecord(0);
            assertThat(fact.getRecordId()).isEqualTo(id);
            assertThat(fact.getModifiedBy()).isEqualTo("admin");
            assertThat(fact.getModifiedAtIso8601()).isNotEmpty();
            assertThat(refreshed.getNursingRecordSaIso8601())
                .isEqualTo(legacy.getNursingRecordSaIso8601());
            clock.when(TimeUtils::getNowUtc).thenReturn(time.plusHours(4));
            assertThat(get(DAY)).isEqualTo(refreshed);
        }
    }

    @Test
    void unchangedValueAndLayoutOnlyEditsLeaveSnapshotAndRecordIntact() {
        long id = add(time);
        get(DAY);
        PatientSnapshot before = stored();

        update(id, 50);
        AddPatientMonitoringTimePointsResp added = writer.addTimePoints(
            AddPatientMonitoringTimePointsReq.newBuilder().setPid(pid).setDeptId(DEPT)
                .addTimePointIso8601(TimeUtils.toIso8601String(time, "UTC")).build(), "admin");
        assertThat(added.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(writer.deleteTimePoint(added.getId(0), "admin").getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);

        assertThat(stored()).isEqualTo(before);
        assertThat(records.findByIdAndIsDeletedFalse(id)).isPresent();
    }

    @Test
    void customObservationGroupReadsStoredMedicationAndHourlyTotalWithinGraceOnly() {
        locks.execute(List.of(LockKeys.deptSystemSettings(
            DEPT, SettingsStore.GET_DEPT_MONITORING_SETTINGS)), () -> {
                settings.saveDeptMonitoringSettingsPB(DEPT, DeptMonitoringSettingsPB.newBuilder()
                    .setHeadCustomTimePointGraceMinutes(1).setTailCustomTimePointGraceMinutes(2)
                    .build(), "admin");
                return null;
            });
        long manual = add(time);
        LocalDateTime start = time.withMinute(0);
        String iv = "intravenous_intake";
        String total = MonEnums.NET_HOURLY_IN_CODE;
        PatientMonitoringRecord template = records.findById(manual).orElseThrow().toBuilder()
            .id(null).source("medication").monitoringParamCode(iv).effectiveTime(start).build();
        List<PatientMonitoringRecord> stored = records.saveAll(List.of(
            template,
            template.toBuilder().source("").monitoringParamCode(total)
                .effectiveTime(start.plusHours(1)).build(),
            template.toBuilder().monitoringParamCode("gastric_intake").build(),
            template.toBuilder().effectiveTime(start.minusMinutes(1)).build(),
            template.toBuilder().effectiveTime(start.plusMinutes(61)).build(),
            template.toBuilder().effectiveTime(time).isDeleted(true).build()));

        // 实记快照只含手录。读取时按自定义组补回已经落库的药液和小时合计。
        assertThat(get(DAY).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(manual);
        assertThat(read(start.plusMinutes(1), start.plusMinutes(59), "test_param5_in", iv, total))
            .extracting(MonitoringRecordFact::recordId)
            .containsExactly(stored.get(0).getId(), manual, stored.get(1).getId());
        assertThat(records.findByPidAndIsDeletedFalse(pid)).hasSize(6);
    }

    @Test
    void monitoringAndBalanceDatesAreMarkedSeparatelyAcrossCutoffsAndOverlappingDays() {
        // 出入量每天 06:00 起，监测日由 09:00 调整为次日 08:00 起，产生一小时重叠。
        LocalDate tomorrow = DAY.plusDays(1);
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 6, 9, ?, FALSE, ?), (?, 6, 8, ?, FALSE, ?)
            """, DEPT, midnight(DAY.minusDays(2)), time, DEPT, midnight(tomorrow), time);
        LocalDateTime cutoff = TimeUtils.getUtcFromLocalDateTime(
            DAY.atTime(9, 0), config.getZoneId());
        LocalDate yesterday = DAY.minusDays(1);
        long early = add(cutoff.minusMinutes(1));
        PatientSnapshotPB previous = ProtoUtils.decodePatientSnapshot(
            snapshots.findByPidAndStatisticsDateIn(pid, List.of(yesterday))
                .getFirst().getPayload());
        PatientSnapshotPB current = ProtoUtils.decodePatientSnapshot(stored().getPayload());
        assertThat(previous.getObservationLmaIso8601()).isNotBlank();
        assertThat(previous.getBalanceLmaIso8601()).isEmpty();
        assertThat(current.getObservationLmaIso8601()).isEmpty();
        assertThat(current.getBalanceLmaIso8601()).isNotBlank();
        long atCutoff = add(cutoff);
        assertThat(get(yesterday).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(early);
        assertThat(get(DAY).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(atCutoff);

        long overlap = add(TimeUtils.getUtcFromLocalDateTime(
            tomorrow.atTime(8, 30), config.getZoneId()));
        assertThat(snapshots.findByPidAndStatisticsDateIn(pid, List.of(DAY, tomorrow)))
            .hasSize(2).allSatisfy(row -> assertThat(ProtoUtils.decodePatientSnapshot(
                row.getPayload()).getObservationLmaIso8601()).isNotBlank());
        assertThat(get(DAY).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(atCutoff, overlap);
        assertThat(get(tomorrow).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(overlap);
        assertThat(read(cutoff, midnight(tomorrow).plusHours(10), "test_param5_in"))
            .extracting(MonitoringRecordFact::recordId).containsExactly(atCutoff, overlap);
    }

    @Test
    void observationReadIncludesFactsFromTheGapBetweenStatisticsDays() {
        LocalDate tomorrow = DAY.plusDays(1);
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 6, 8, ?, FALSE, ?), (?, 6, 9, ?, FALSE, ?)
            """, DEPT, midnight(DAY.minusDays(2)), time, DEPT, midnight(tomorrow), time);
        LocalDateTime gap = TimeUtils.getUtcFromLocalDateTime(
            tomorrow.atTime(8, 0), config.getZoneId());
        long before = add(gap.minusMinutes(1));
        long between = add(gap);
        long after = add(gap.plusHours(1));
        assertThat(get(DAY).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(before);
        assertThat(get(tomorrow).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(after);
        assertThat(read(gap.minusMinutes(1), gap.plusMinutes(61), "test_param5_in"))
            .extracting(MonitoringRecordFact::recordId).containsExactly(before, between, after);
        assertThat(read(gap, gap.plusHours(1), "test_param5_in"))
            .extracting(MonitoringRecordFact::recordId).containsExactly(between);
    }

    @Test
    void snapshotWriteFailureRollsBackTheManualRecord() {
        get(DAY);
        PatientSnapshot before = stored();
        jdbc.execute("""
            ALTER TABLE patient_snapshots ADD CONSTRAINT reject_observation_mark
            CHECK (pid <> %d OR last_modified_at IS NULL)
            """.formatted(pid));
        try {
            assertThatThrownBy(() -> add(time)).isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc.execute("ALTER TABLE patient_snapshots DROP CONSTRAINT reject_observation_mark");
        }
        assertThat(stored()).isEqualTo(before);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        long id = add(time);
        assertThat(get(DAY).getObservation().getRecord(0).getRecordId()).isEqualTo(id);
    }

    @Test
    void refreshWaitsForWritingAndSeesTheCommittedFact() throws Exception {
        get(DAY);
        long snapshotId = stored().getId();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<Long>> results = transactions.execute(status -> {
                // 将业务写入停在患者日快照更新，独立连接发起刷新应等待该患者的快照锁。
                int holder = jdbc.queryForObject("""
                    SELECT pg_backend_pid() FROM patient_snapshots WHERE id = ? FOR UPDATE
                    """, Integer.class, snapshotId);
                Future<Long> writing = pool.submit(() -> add(time));
                int writingPid = awaitBlocked(holder, "patient_snapshots");
                Future<Long> reading = pool.submit(() -> {
                    PatientSnapshotPB day = get(DAY);
                    assertThat(day.getBalanceLmaIso8601()).isNotBlank();
                    assertThat(day.getBalanceSaIso8601()).isNotBlank();
                    return day.getObservation().getRecord(0).getRecordId();
                });
                awaitBlocked(writingPid, "app_transaction_locks");
                return List.of(writing, reading);
            });
            long id = results.getFirst().get(10, TimeUnit.SECONDS);
            assertThat(results.getLast().get(10, TimeUnit.SECONDS)).isEqualTo(id);
        }
    }

    private int awaitBlocked(int holder, String table) {
        return await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
            SELECT coalesce(min(pid), 0) FROM pg_stat_activity
            WHERE datname = current_database() AND ? = ANY(pg_blocking_pids(pid))
              AND query ILIKE ?
            """, Integer.class, holder, "%" + table + "%"), backend -> backend > 0);
    }

    private List<MonitoringRecordFact> read(
        LocalDateTime start, LocalDateTime end, String... codes
    ) {
        RecordQueryContext context = new RecordQueryContext(pid, DEPT, "admin",
            MonitoringRecordPreparationPB.getDefaultInstance());
        ObservationQuery query = new ObservationQuery(context, new RecordTimeRange(start, end));
        MonitoringGroupBetaPB.Builder group = MonitoringGroupBetaPB.newBuilder()
            .setGroupType(MonEnums.GROUP_TYPE_MONITORING);
        for (String code : codes) group.addParam(MonitoringParamPB.newBuilder().setCode(code));
        return reader.read(query, List.of(group.build()));
    }

    private long add(LocalDateTime recordedAt) {
        AddPatientMonitoringRecordResp response = writer.addRecord(
            AddPatientMonitoringRecordReq.newBuilder().setPid(pid).setDeptId(DEPT)
                .setParamCode("test_param5_in")
                .setValue(GenericValuePB.newBuilder().setFloatVal(50))
                .setRecordedAtIso8601(TimeUtils.toIso8601String(recordedAt, "UTC")).build(),
            "admin");
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response.getId();
    }

    private void update(long id, float value) {
        assertThat(writer.updateRecord(UpdatePatientMonitoringRecordReq.newBuilder().setId(id)
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build(), "admin")
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private LocalDateTime midnight(LocalDate day) {
        return TimeUtils.getDayMidnightUtc(day, ZoneId.of(config.getZoneId()));
    }

    private PatientSnapshotPB get(LocalDate day) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result = service.get(pid, List.of(day), false);
        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return result.getSecond().getFirst();
    }

    private PatientSnapshot stored() {
        return snapshots.findByPidAndStatisticsDateIn(pid, List.of(DAY)).getFirst();
    }

    private static final String DEPT = "10044";
    private static final LocalDate DAY = LocalDate.of(2025, 6, 10);

    @Autowired private Config config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientSnapshotRepository snapshots;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientRecordWriter writer;
    @Autowired private ObservationSnapshotReader reader;
    @Autowired private SettingsStore settings;
    @Autowired private LockExecutor locks;
    @Autowired private SnapshotService service;
    private LocalDateTime time;
    private long pid;
}
