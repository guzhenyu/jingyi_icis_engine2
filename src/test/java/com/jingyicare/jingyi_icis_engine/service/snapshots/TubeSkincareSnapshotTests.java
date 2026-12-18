package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.UnknownFieldSet;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientTubeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetTubeViewsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientOverviewService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Interval;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.PatientTubeWriter;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.TubeReportMapper;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class TubeSkincareSnapshotTests extends TestsBase {
    @BeforeEach
    void prepare() {
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        jdbc.update("INSERT INTO patient_records (id, dept_id, admission_time) VALUES (?, ?, ?)",
            PID, DEPT, start(-5));
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 6, 8, ?, ?, false)
            """, DEPT, start(-5), start(-5));
        tubeType = jdbc.queryForObject("""
            INSERT INTO tube_types (dept_id, type, name, display_order, is_deleted, is_disabled)
            VALUES (?, 'test', '导管', 1, false, false) RETURNING id
            """, Integer.class, DEPT);
        skinType = jdbc.queryForObject("""
            INSERT INTO skincare_types (dept_id, type, name, is_deleted)
            VALUES (?, 'test', '皮肤', false) RETURNING id
            """, Integer.class, DEPT);
    }

    @AfterEach
    void cleanup() {
        for (String table : List.of("patient_tube_status_records", "patient_tube_attrs")) {
            jdbc.update("DELETE FROM " + table + " WHERE patient_tube_record_id IN "
                + "(SELECT id FROM patient_tube_records WHERE pid = ?)", PID);
        }
        for (String table : List.of("tube_type_statuses", "tube_type_attributes")) {
            jdbc.update("DELETE FROM " + table + " WHERE tube_type_id = ?", tubeType);
        }
        for (String target : List.of("record", "plan")) {
            String base = "patient_skincare_" + target;
            jdbc.update("DELETE FROM " + base + "_attrs WHERE " + base + "_id IN "
                + "(SELECT id FROM " + base + "s WHERE pid = ?)", PID);
            jdbc.update("DELETE FROM " + base + "s WHERE pid = ?", PID);
        }
        jdbc.update("DELETE FROM patient_tube_records WHERE pid = ?", PID);
        jdbc.update("DELETE FROM tube_types WHERE id = ?", tubeType);
        jdbc.update("DELETE FROM skincare_type_attributes WHERE skincare_type_id = ?", skinType);
        jdbc.update("DELETE FROM skincare_types WHERE id = ?", skinType);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", PID);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?)",
            LockKeys.patientSnapshot(PID),
            LockKeys.patientTubeRecord(PID),
            LockKeys.medicationOrderGroup(PID));
    }

    @Test
    void batchesSilentDaysChangeoverRecoveryAndHistoricalMaintenanceWithoutMixingSigners() {
        long old = tube(start(0).plusHours(1), start(2));
        long next = tube(start(2), null);
        jdbc.update("""
            UPDATE patient_tube_records SET prev_tube_record_id = ?, root_tube_record_id = ?,
                is_unplanned_removal = false WHERE id = ?
            """, old, old, next);
        int attr = jdbc.queryForObject("""
            INSERT INTO tube_type_attributes (tube_type_id, attribute, name, ui_type,
                opt_value, default_value, display_order, is_deleted)
            VALUES (?, 'depth', '深度', 1, '', '', 1, false) RETURNING id
            """, Integer.class, tubeType);
        jdbc.update("""
            INSERT INTO patient_tube_attrs (patient_tube_record_id, tube_attr_id, value)
            VALUES (?, ?, '18')
            """, old, attr);
        LocalDateTime late = start(3).plusNanos(123_456_000);
        status(old, late, "a", "a1");
        status(old, late, "a", "a2");
        status(old, late, "b", "b1");
        status(next, start(2), "b", "b2");
        planWithRecord();
        List<PatientSnapshotPB> cold = read(1, 2, false, -1, 1, 2, 3, 1);
        assertThat(cold).hasSize(4).allSatisfy(day -> {
            assertThat(day.getTubeRecordSaIso8601()).isNotBlank();
            assertThat(day.getSkincareSaIso8601()).isNotBlank();
        });
        assertThat(cold.getFirst().getTubeRecordsCount()).isZero();
        assertThat(cold.getFirst().getSkincarePlansCount()).isZero();
        PatientSnapshotPB silent = cold.get(1);
        assertThat(silent.getTubeRecordsCount()).isOne();
        assertThat(silent.getTubeRecords(0).getTimeStatusCount()).isZero();
        assertThat(silent.getSkincarePlansCount()).isOne();
        assertThat(silent.getSkincareRecordsCount()).isZero();
        PatientSnapshotPB boundary = cold.get(2);
        assertThat(boundary.getTubeRecordsCount()).isEqualTo(2);
        assertThat(boundary.getTubeRecords(0).hasIsUnplannedRemoval()).isFalse();
        PatientTubeDayEntryPB replacement = boundary.getTubeRecords(1);
        assertThat(replacement.getRecord().getPatientTubeRecordId()).isEqualTo(next);
        assertThat(replacement.getPrevTubeRecordId()).isEqualTo(old);
        assertThat(replacement.getRootTubeRecordId()).isEqualTo(old);
        assertThat(replacement.hasIsUnplannedRemoval()).isTrue();
        assertThat(replacement.getIsUnplannedRemoval()).isFalse();
        assertThat(replacement.getTimeStatusCount()).isOne();
        assertThat(boundary.getSkincarePlans(0).getAttr(0).hasValue()).isTrue();
        assertThat(boundary.getSkincareRecords(0).getAttr(0).hasValue()).isTrue();
        assertThat(boundary.getSkincareRecords(0).getPatientSkincarePlanId())
            .isEqualTo(boundary.getSkincarePlans(0).getId());
        PatientSnapshotPB after = cold.getLast();
        assertThat(after.getSkincarePlansCount()).isZero();
        assertThat(after.getSkincareRecordsCount()).isZero();
        assertThat(after.getTubeRecordsCount()).isEqualTo(2);
        PatientTubeDayEntryPB parent = after.getTubeRecords(0);
        assertThat(parent.getRecord().getRemovedAtIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(start(2), "UTC"));
        assertThat(parent.getRecord().getAttributesCount()).isOne();
        assertThat(parent.getAttributeRecordIds(0)).isPositive();
        assertThat(parent.getStatusRecordIdsList()).hasSize(3).doesNotHaveDuplicates();
        TubeReportMapper.Rows rows = TubeReportMapper.rows(List.of(after, after),
            start(3), start(4), start(3).minusHours(4));
        assertThat(rows.records()).singleElement().satisfies(row ->
            assertThat(row.getId()).isEqualTo(next));
        assertThat(rows.statuses().get(old)).hasSize(3);
        assertThat(parent.getTimeStatusCount()).isEqualTo(2);
        assertThat(parent.getTimeStatus(0).getStatusCount()).isEqualTo(2);
        assertThat(parent.getTimeStatus(0).getRecordedAtIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(late, "UTC"));
        assertThat(parent.getTimeStatus(1).getRecordedBy()).isEqualTo("b");
        GetTubeViewsResp overview = doctors.getTubeViews("""
            {"pid":"%d","containsActiveTube":true,"containsRemovedTube":true}
            """.formatted(PID));
        assertThat(overview.getTubeCount()).isEqualTo(2);
        assertThat(overview.getTube(0).getPatientTubeId()).isEqualTo(next);
        assertThat(overview.getTube(1).getPatientTubeId()).isEqualTo(old);
        assertThat(overview.getTube(1).getIsRemoved()).isTrue();
        assertThat(overview.getTube(1).getInsertedBy()).isEqualTo("nurse");
        assertThat(overview.getTube(1).getAttributeList())
            .isEqualTo(parent.getRecord().getAttributesList());
        List<String> versions = versions();
        assertThat(read(0, 0, false, 3, 2, 1, -1)).isEqualTo(cold);
        assertThat(versions()).isEqualTo(versions);
        jdbc.update("""
            UPDATE patient_tube_status_records SET is_deleted = true
            WHERE patient_tube_record_id = ?
            """, old);
        assertThat(read(1, 2, true, 3).getFirst().getTubeRecordsCount()).isOne();
    }

    @Test
    void upgradesLegacyReportsAndRefreshesLaterDaysWhenTheRootIsDeleted() {
        long root = tube(start(0), start(1));
        long child = tube(start(1), null);
        jdbc.update("""
            UPDATE patient_tube_records SET prev_tube_record_id = ?, root_tube_record_id = ?,
                tube_name = '换管' WHERE id = ?
            """, root, root, child);
        status(child, start(3), "nurse", "depth");
        planWithRecord();
        jdbc.update("""
            UPDATE patient_skincare_records SET modified_by = '88', created_at = ? WHERE pid = ?
            """, start(3), PID);
        PatientSnapshotPB.Builder legacy = read(1, 2, false, 3).getFirst().toBuilder()
            .clearSkincareRecordPlans();
        legacy.getSkincareRecordsBuilder(0).clearModifiedBy();
        legacy.getTubeRecordsBuilder(0).clearStatusRecordIds().clearRootTubeName()
            .clearChainInsertedAtIso8601();
        jdbc.update("""
            UPDATE patient_snapshots SET payload = ? WHERE pid = ? AND statistics_date = ?
            """, ProtoUtils.encodePatientSnapshot(legacy.build()), PID, DAY.plusDays(3));

        PatientSnapshotPB restored = read(1, 2, false, 3).getFirst();
        PatientTubeDayEntryPB segment = restored.getTubeRecords(0);
        assertThat(segment.getRootTubeName()).isEqualTo("导管");
        assertThat(segment.getChainInsertedAtIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(start(0), "UTC"));
        assertThat(segment.getStatusRecordIds(0)).isPositive();
        assertThat(restored.getSkincarePlansCount()).isZero();
        assertThat(restored.getSkincareRecordPlans(0).getAttrCount()).isOne();
        assertThat(restored.getSkincareRecords(0).getModifiedBy()).isEqualTo("88");
        assertThat(read(0, 0, false, 3)).containsExactly(restored);

        DeletePatientTubeReq delete = DeletePatientTubeReq.newBuilder()
            .setPatientTubeRecordId(root).build();
        assertThat(tubeWriter.delete(delete, new CurrentAccount("a", "1", "护士")))
            .isEqualTo(StatusCode.OK);
        PatientTubeDayEntryPB changed = read(1, 0, false, 3).getFirst().getTubeRecords(0);
        assertThat(changed.getRootTubeName()).isEqualTo("换管");
        assertThat(changed.getChainInsertedAtIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(start(1), "UTC"));
    }

    @Test
    void isolatesModulesForClosedAndOpenIntervalsIncludingPreviouslyCachedFutureDates() {
        read(1, 2, false, -1, 0, 1, 2, 3, 4, 7300);
        List<String> versions = versions();
        locks.execute(List.of(LockKeys.patientSnapshot(PID)), () -> {
            LocalDateTime now = TimeUtils.getNowUtc();
            service.markMonitoringIntervals(Kind.TUBE_RECORD, PID,
                List.of(new Interval(start(0), start(1))), List.of(start(3)), now);
            service.markMonitoringIntervals(Kind.SKINCARE, PID,
                List.of(new Interval(start(4), null)), List.of(), now);
            return null;
        });
        assertThat(versions().get(0)).isEqualTo(versions.get(0));
        assertThat(versions().get(3)).isEqualTo(versions.get(3));
        read(0, 0, false, -1, 2);
        assertThat(read(1, 0, false, 0, 1, 3)).allSatisfy(day -> {
            assertThat(day.getTubeRecordLmaIso8601()).isNotBlank();
            assertThat(day.getSkincareLmaIso8601()).isEmpty();
        });
        assertThat(read(0, 2, false, 4, 7300)).allSatisfy(day -> {
            assertThat(day.getSkincareLmaIso8601()).isNotBlank();
            assertThat(day.getTubeRecordLmaIso8601()).isEmpty();
        });
    }

    @Test
    void fillsMissingFieldsWithoutLosingPriorModulesOrUnknownDataAndRollsBackCorruptDay() {
        PatientSnapshotPB legacy = read(1, 2, false, 0, 1).getFirst().toBuilder()
            .clearTubeRecordSaIso8601().clearSkincareSaIso8601()
            .setUnknownFields(UnknownFieldSet.newBuilder().mergeVarintField(999, 7).build())
            .build();
        jdbc.update("""
            UPDATE patient_snapshots SET payload = ? WHERE pid = ? AND statistics_date = ?
            """, ProtoUtils.encodePatientSnapshot(legacy), PID, DAY);
        String version = versions().getLast();
        PatientSnapshotPB restored = read(1, 2, false, 0, 1).getFirst();
        assertThat(restored.toBuilder().clearTubeRecordSaIso8601()
            .clearSkincareSaIso8601().build()).isEqualTo(legacy);
        assertThat(versions().getLast()).isEqualTo(version);
        planWithRecord();
        jdbc.update("""
            UPDATE patient_skincare_record_attrs SET value = '!'
            WHERE patient_skincare_record_id IN (SELECT id FROM patient_skincare_records
                WHERE pid = ?)
            """, PID);
        List<String> before = versions();
        Pair<ReturnCode, List<PatientSnapshotPB>> response =
            service.get(PID, List.of(DAY, DAY.plusDays(2)), true);
        assertThat(response.getFirst().getCode()).isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(response.getSecond()).isEmpty();
        assertThat(versions()).isEqualTo(before);
    }

    private long tube(LocalDateTime from, LocalDateTime to) {
        return jdbc.queryForObject("""
            INSERT INTO patient_tube_records
                (pid, tube_type_id, tube_name, inserted_at, inserted_by, removed_at, is_deleted)
            VALUES (?, ?, '导管', ?, 'nurse', ?, false) RETURNING id
            """, Long.class, PID, tubeType, from, to);
    }

    private void status(long id, LocalDateTime at, String by, String code) {
        jdbc.update("""
            INSERT INTO tube_type_statuses (tube_type_id, status, name, ui_type,
                opt_value, default_value, display_order, is_deleted)
            VALUES (?, ?, ?, 1, '', '', 1, false)
            """, tubeType, code, code);
        jdbc.update("""
            INSERT INTO patient_tube_status_records
                (patient_tube_record_id, tube_status_id, value, recorded_by,
                 recorded_at, is_deleted)
            VALUES (?, (SELECT id FROM tube_type_statuses
                WHERE tube_type_id = ? AND status = ?), '正常', ?, ?, false)
            """, id, tubeType, code, by, at);
    }

    private void planWithRecord() {
        int attr = jdbc.queryForObject("""
            INSERT INTO skincare_type_attributes
                (skincare_type_id, attr_code, attr_name, attr_type_pb, display_order,
                 is_initial, is_maintenance, show_in_table, is_deleted)
            VALUES (?, 'depth', '深度', '', 1, true, true, true, false) RETURNING id
            """, Integer.class, skinType);
        long plan = jdbc.queryForObject("""
            INSERT INTO patient_skincare_plans
                (dept_id, pid, skincare_type_id, created_at, audited_at, is_deleted)
            VALUES (?, ?, ?, ?, ?, false) RETURNING id
            """, Long.class, DEPT, PID, skinType, start(0), start(2));
        long record = jdbc.queryForObject("""
            INSERT INTO patient_skincare_records
                (dept_id, pid, patient_skincare_plan_id, created_at, is_deleted)
            VALUES (?, ?, ?, ?, false) RETURNING id
            """, Long.class, DEPT, PID, plan, start(2));
        jdbc.update("""
            INSERT INTO patient_skincare_plan_attrs
                (patient_skincare_plan_id, skincare_attr_id, value, is_deleted)
            VALUES (?, ?, '', false)
            """, plan, attr);
        jdbc.update("""
            INSERT INTO patient_skincare_record_attrs
                (patient_skincare_record_id, skincare_attr_id, value, is_deleted)
            VALUES (?, ?, '', false)
            """, record, attr);
    }

    private List<PatientSnapshotPB> read(int tubes, int skin, boolean force, Integer... offsets) {
        Logger logger = (Logger) LoggerFactory.getLogger(JdbcTemplate.class);
        Level before = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            List<LocalDate> days = List.of(offsets).stream().map(DAY::plusDays).toList();
            Pair<ReturnCode, List<PatientSnapshotPB>> result = service.get(PID, days, force);
            assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
            List<String> sql = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(statement -> statement.contains("WITH ORDINALITY")).toList();
            assertThat(sql.stream().filter(s -> s.contains("patient_tube_attrs"))).hasSize(tubes);
            assertThat(sql.stream().filter(s -> s.contains("patient_skincare_"))).hasSize(skin);
            return result.getSecond();
        } finally {
            logger.setLevel(before);
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private List<String> versions() {
        return jdbc.queryForList("""
            SELECT xmin::text FROM patient_snapshots WHERE pid = ? ORDER BY statistics_date
            """, String.class, PID);
    }

    private LocalDateTime start(int offset) {
        return TimeUtils.getUtcFromLocalDateTime(DAY.plusDays(offset).atTime(8, 0),
            config.getZoneId());
    }

    private static final long PID = 9_317_481L;
    private static final String DEPT = "snapshot-tube-skin";
    private static final LocalDate DAY = LocalDate.of(2025, 5, 12);
    @Autowired private Config config;
    @Autowired private SnapshotService service;
    @Autowired private PatientTubeWriter tubeWriter;
    @Autowired private LockExecutor locks;
    @Autowired private PatientOverviewService doctors;
    @Autowired private JdbcTemplate jdbc;
    private int tubeType;
    private int skinType;
}
