package com.jingyicare.jingyi_icis_engine.service.tubes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.*;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class PatientTubeTransactionTests extends TestsBase {
    @BeforeEach
    void setupTube() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        jdbc.update("""
            INSERT INTO patient_records (id, dept_id, admission_time) VALUES (?, ?, ?)
            """, PID, DEPT, TIME.minusDays(1));
        jdbc.update("""
            INSERT INTO tube_types (id, dept_id, type, name, display_order, is_deleted, is_disabled)
            VALUES (?, ?, 't1', 'T', 1, false, false), (?, ?, ?, 'D', 2, false, false)
            """, TYPE, DEPT, DRAINAGE, DEPT, config.getTube().getDrainageTubeType());
        jdbc.update("""
            INSERT INTO tube_type_attributes (id, tube_type_id, attribute, name, ui_type,
                opt_value, default_value, display_order, is_deleted)
            VALUES (?, ?, 'first', 'first', 1, '', '', 1, false),
                   (?, ?, 'second', 'second', 1, '', '', 2, false)
            """, ATTR, TYPE, ATTR + 1, TYPE);
        jdbc.update("""
            INSERT INTO tube_type_statuses (id, tube_type_id, status, name, ui_type,
                opt_value, default_value, display_order, is_deleted)
            VALUES (?, ?, 'value', 'value', 1, '', '', 1, false),
                   (?, ?, 'other', 'other', 1, '', '', 2, false)
            """, STATUS, TYPE, STATUS + 1, TYPE);
        jdbc.update("""
            INSERT INTO balance_stats_shifts (dept_id, start_hour, mon_start_hour,
                effective_time, modified_at, is_deleted) VALUES (?, 8, 8, ?, ?, false)
            """, DEPT, TIME.minusDays(30), TIME);
    }

    @AfterEach
    void cleanupTube() {
        pool.shutdownNow();
        SecurityContextHolder.clearContext();
        jdbc.update("""
            DELETE FROM patient_tube_status_records WHERE patient_tube_record_id IN (
                SELECT id FROM patient_tube_records WHERE pid = ?)
            """, PID);
        jdbc.update("""
            DELETE FROM patient_tube_attrs WHERE patient_tube_record_id IN (
                SELECT id FROM patient_tube_records WHERE pid = ?)
            """, PID);
        jdbc.update("DELETE FROM patient_tube_records WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", PID);
        jdbc.update("DELETE FROM tube_type_statuses WHERE tube_type_id = ?", TYPE);
        jdbc.update("DELETE FROM tube_type_attributes WHERE tube_type_id = ?", TYPE);
        jdbc.update("DELETE FROM tube_types WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM monitoring_params WHERE code = ?", code());
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?)",
            LockKeys.patientSnapshot(PID), LockKeys.medicationOrderGroup(PID),
            LockKeys.patientTubeRecord(PID), LockKeys.tubeType(DEPT));
    }

    @Test
    void drainageLifecycleRefreshesAlreadyReadDaysAndRetainsTheChainStart() {
        assertThat(day(2).getTubeRecordsList()).isEmpty();
        long first = add(DRAINAGE).getId();
        PatientSnapshotPB inserted = day(2);
        assertThat(inserted.getTubeRecords(0).getRecord().getPatientTubeRecordId())
            .isEqualTo(first);
        assertThat(hasParam()).isTrue();
        assertThat(drainage.listParamCodes(List.of(inserted), TIME.plusDays(2),
            TIME.plusDays(3))).containsExactly(code());

        long next = service.replacePatientTube(ProtoUtils.protoToJson(
            ReplacePatientTubeReq.newBuilder().setReplacedTubeRecordId(first)
                .setRemovedAtIso8601(iso(TIME.plusDays(1))).build())).getId();
        assertThat(next).isPositive();
        PatientTubeDayEntryPB replacement = day(2).getTubeRecords(0);
        assertThat(replacement.getRecord().getPatientTubeRecordId()).isEqualTo(next);
        assertThat(replacement.getRootTubeRecordId()).isEqualTo(first);
        assertThat(replacement.getChainInsertedAtIso8601()).isEqualTo(iso(TIME));
        String earlier = iso(TIME.minusHours(1));
        assertThat(service.updatePatientTubeAttr(ProtoUtils.protoToJson(
            UpdatePatientTubeAttrReq.newBuilder().setPatientTubeRecordId(first)
                .setInsertedAtIso8601(earlier).build())).getRt().getCode()).isZero();
        assertThat(day(2).getTubeRecords(0).getChainInsertedAtIso8601()).isEqualTo(earlier);

        assertThat(service.retainTubeOnDischarge(ProtoUtils.protoToJson(
            RetainTubeOnDischargeReq.newBuilder().setPatientTubeRecordId(next)
                .setIsRetain(1).build())).getRt().getCode()).isZero();
        assertThat(day(2).getTubeRecords(0).getRecord().getIsRetainedOnDischarge()).isOne();
        assertThat(service.removePatientTube(ProtoUtils.protoToJson(
            RemovePatientTubeReq.newBuilder().setPatientTubeRecordId(next)
                .setRemovedAtIso8601(iso(TIME.plusHours(30))).build())).getRt().getCode()).isZero();
        assertThat(day(2).getTubeRecordsList()).isEmpty();
        assertThat(service.updatePatientTubeAttr(ProtoUtils.protoToJson(
            UpdatePatientTubeAttrReq.newBuilder().setPatientTubeRecordId(next)
                .setRemovedAtIso8601(iso(TIME.plusDays(2))).build())).getRt().getCode()).isZero();
        assertThat(day(2).getTubeRecordsCount()).isOne();
        assertThat(service.deletePatientTube(ProtoUtils.protoToJson(
            DeletePatientTubeReq.newBuilder().setPatientTubeRecordId(next).build()))
            .getRt().getCode()).isZero();
        assertThat(day(2).getTubeRecordsList()).isEmpty();
    }

    @Test
    void legacyRootWithoutSelfReferenceRefreshesWhenEarlierSegmentIsDeleted() {
        long root = add(TYPE).getId();
        jdbc.update("UPDATE patient_tube_records SET root_tube_record_id = NULL WHERE id = ?",
            root);
        LocalDateTime earlier = TIME.minusDays(1);
        long old = jdbc.queryForObject("""
            INSERT INTO patient_tube_records (pid, tube_type_id, tube_name, inserted_at,
                inserted_by, removed_at, root_tube_record_id, is_deleted)
            VALUES (?, ?, '旧段', ?, 'nurse', ?, ?, false) RETURNING id
            """, Long.class, PID, TYPE, earlier, earlier.plusHours(1), root);
        long later = jdbc.queryForObject("""
            INSERT INTO patient_tube_records (pid, tube_type_id, tube_name, inserted_at,
                inserted_by, root_tube_record_id, is_deleted)
            VALUES (?, ?, '后段', ?, 'nurse', ?, false) RETURNING id
            """, Long.class, PID, TYPE, TIME.plusDays(1), old);
        assertThat(day(0).getTubeRecords(0).getChainInsertedAtIso8601()).isEqualTo(iso(earlier));
        assertThat(day(2).getTubeRecords(1).getRootTubeName()).isEqualTo("旧段");
        assertThat(service.deletePatientTube(ProtoUtils.protoToJson(
            DeletePatientTubeReq.newBuilder().setPatientTubeRecordId(old).build()))
            .getRt().getCode()).isZero();
        assertThat(day(0).getTubeRecords(0).getChainInsertedAtIso8601()).isEqualTo(iso(TIME));
        PatientTubeDayEntryPB refreshed = day(2).getTubeRecords(1);
        assertThat(refreshed.getRecord().getPatientTubeRecordId()).isEqualTo(later);
        assertThat(refreshed.getRootTubeName()).isEqualTo("后段");
    }

    @Test
    void maintenanceDeletionAndReentryRefreshTheOriginalDayAtFullPrecision() {
        long id = add(TYPE).getId();
        LocalDateTime at = TIME.plusNanos(123_456_000);
        assertThat(day(0).getTubeRecords(0).getTimeStatusList()).isEmpty();
        assertThat(mark(id, at, STATUS)).isZero();
        PatientTubeDayEntryPB before = day(0).getTubeRecords(0);
        assertThat(before.getTimeStatus(0).getRecordedAtIso8601()).isEqualTo(iso(at));
        assertThat(service.deletePatientTubeStatus(ProtoUtils.protoToJson(
            DeletePatientTubeStatusReq.newBuilder().setPatientTubeRecordId(id)
                .setRecordedAtIso8601(iso(at)).build())).getRt().getCode()).isZero();
        assertThat(day(0).getTubeRecords(0).getTimeStatusList()).isEmpty();
        assertThat(mark(id, at, STATUS)).isZero();
        assertThat(day(0).getTubeRecords(0).getStatusRecordIds(0))
            .isNotEqualTo(before.getStatusRecordIds(0));
    }

    @Test
    void removedTubeStillProtectsDrainageKindUntilSoftDeleted() {
        long id = add(DRAINAGE).getId();
        String remove = ProtoUtils.protoToJson(RemovePatientTubeReq.newBuilder()
            .setPatientTubeRecordId(id).setRemovedAtIso8601(iso(TIME.plusHours(3))).build());
        assertThat(service.removePatientTube(remove).getRt().getCode()).isZero();
        String delete = ProtoUtils.protoToJson(
            DeleteTubeTypeReq.newBuilder().setTubeTypeId(DRAINAGE).build());
        assertThat(metadata.deleteTubeType(delete).getRt().getCode())
            .isEqualTo(StatusCode.DRAINAGE_TUBE_TYPE_IN_USE_VALUE);
        assertThat(changeType(DRAINAGE, "other")).isEqualTo(
            StatusCode.DRAINAGE_TUBE_TYPE_IN_USE_VALUE);
        assertThat(changeType(DRAINAGE, config.getTube().getDrainageTubeType())).isZero();
        assertThat(jdbc.queryForObject("SELECT name FROM tube_types WHERE id = ?",
            String.class, DRAINAGE)).isEqualTo(NAME);
        assertThat(metadata.disableTubeType(ProtoUtils.protoToJson(DisableTubeTypeReq
            .newBuilder().setTubeTypeId(DRAINAGE).setIsDisabled(1).build()))
            .getRt().getCode()).isZero();
        assertThat(metadata.deleteTubeType(delete).getRt().getCode())
            .isEqualTo(StatusCode.DRAINAGE_TUBE_TYPE_IN_USE_VALUE);
        assertThat(service.deletePatientTube(ProtoUtils.protoToJson(DeletePatientTubeReq
            .newBuilder().setPatientTubeRecordId(id).setDeleteReason("测试").build()))
            .getRt().getCode()).isZero();
        assertThat(changeType(DRAINAGE, "other")).isZero();
        assertThat(changeType(DRAINAGE, config.getTube().getDrainageTubeType())).isZero();
        assertThat(metadata.deleteTubeType(delete).getRt().getCode()).isZero();
    }

    @Test
    void rechecksPatientReferencesAfterAcquiringTypeLock() throws Exception {
        int code = whileWaiting(LockKeys.tubeType(DEPT),
            () -> changeType(TYPE, config.getTube().getDrainageTubeType()),
            () -> jdbc.update("""
                INSERT INTO patient_tube_records
                    (pid, tube_type_id, tube_name, inserted_by, inserted_at, is_deleted)
                VALUES (?, ?, ?, 'nurse', ?, false)
                """, PID, TYPE, NAME, TIME));
        assertThat(code).isEqualTo(StatusCode.DRAINAGE_TUBE_TYPE_IN_USE_VALUE);
        assertThat(jdbc.queryForObject("SELECT type FROM tube_types WHERE id = ?",
            String.class, TYPE)).isEqualTo("t1");
        assertThat(hasParam()).isFalse();
    }

    private int changeType(int id, String kind) {
        return metadata.updateTubeType(ProtoUtils.protoToJson(AddTubeTypeReq.newBuilder()
            .setDepartmentId(DEPT).setTubeType(TubeTypePB.newBuilder().setId(id)
                .setType(kind).setName(NAME)).build())).getRt().getCode();
    }

    @Test
    void sameNameAndConcurrentReplacementsCreateOneSuccessor() throws Exception {
        List<Integer> inserts = race(() -> add(TYPE).getRt().getCode());
        assertThat(inserts).containsExactlyInAnyOrder(0, StatusCode.PATIENT_TUBE_EXIST_VALUE);
        long old = jdbc.queryForObject("SELECT id FROM patient_tube_records WHERE pid = ?",
            Long.class, PID);
        String request = ProtoUtils.protoToJson(ReplacePatientTubeReq.newBuilder()
            .setReplacedTubeRecordId(old).setRemovedAtIso8601(iso(TIME.plusHours(3)))
            .setNewTubeName(NAME).setNewTubeTypeId(TYPE).addAttributes(attr(ATTR, "new")).build());
        List<Integer> results = race(() -> service.replacePatientTube(request).getRt().getCode());
        assertThat(results).containsExactlyInAnyOrder(0, StatusCode.PATIENT_TUBE_NOT_FOUND_VALUE);
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_tube_records n
            JOIN patient_tube_records p ON p.id = n.prev_tube_record_id
            JOIN patient_tube_attrs a ON n.id = a.patient_tube_record_id
            WHERE n.pid = ? AND p.id = ? AND n.root_tube_record_id = p.id
              AND p.removed_at = n.inserted_at AND n.removed_at IS NULL AND a.value = 'new'
            """, Integer.class, PID, old)).isOne();
        assertThat(mark(old, TIME.plusHours(3), STATUS))
            .isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
    }

    @Test
    void handoverIsFixedOnBothSidesButOrdinaryEditsPreserveItsFullPrecision() {
        long first = add(TYPE).getId();
        LocalDateTime handover = TIME.plusHours(2).plusSeconds(15).plusNanos(145_000);
        String replace = ProtoUtils.protoToJson(ReplacePatientTubeReq.newBuilder()
            .setReplacedTubeRecordId(first).setRemovedAtIso8601(iso(handover))
            .setNewTubeTypeId(TYPE).build());
        long next = service.replacePatientTube(replace).getId();
        assertThat(next).isPositive();
        seedSnapshot(TIME);
        String before = snapshotState();
        UpdatePatientTubeAttrReq.Builder left = UpdatePatientTubeAttrReq.newBuilder()
            .setPatientTubeRecordId(first).setNote("前段")
            .setRemovedAtIso8601(iso(handover.plusMinutes(1)));
        UpdatePatientTubeAttrReq.Builder right = UpdatePatientTubeAttrReq.newBuilder()
            .setPatientTubeRecordId(next).setNote("后段")
            .setInsertedAtIso8601(iso(handover.minusSeconds(1)));
        for (UpdatePatientTubeAttrReq.Builder edit : List.of(left, right)) {
            GenericResp rejected = service.updatePatientTubeAttr(ProtoUtils.protoToJson(
                edit.build()));
            assertThat(rejected.getRt().getCode()).isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
            assertThat(rejected.getRt().getMsg()).contains("不能单独修改换管交接时间");
        }
        assertThat(snapshotState()).isEqualTo(before);
        assertThat(jdbc.queryForList("""
            SELECT note FROM patient_tube_records WHERE pid = ?
            """, String.class, PID)).containsOnly("");
        String minute = TimeUtils.toIso8601String(handover, "UTC");
        left.setInsertedAtIso8601(iso(TIME.minusHours(1))).setRemovedAtIso8601(minute);
        right.setInsertedAtIso8601(minute).setRemovedAtIso8601(iso(TIME.plusHours(5)));
        for (UpdatePatientTubeAttrReq.Builder edit : List.of(left, right)) {
            GenericResp saved = service.updatePatientTubeAttr(ProtoUtils.protoToJson(edit.build()));
            assertThat(saved.getRt().getCode()).isZero();
        }
        assertThat(jdbc.queryForObject("""
            SELECT p.inserted_at = ? AND p.removed_at = ? AND n.inserted_at = ?
              AND n.removed_at = ? AND p.note = '前段' AND n.note = '后段'
            FROM patient_tube_records p JOIN patient_tube_records n ON p.id = n.prev_tube_record_id
            WHERE n.id = ?
            """, Boolean.class, TIME.minusHours(1), handover, handover, TIME.plusHours(5), next))
            .isTrue();
    }

    @Test
    void patientInsertionLeavesConfiguredDrainageDictionaryUntouched() {
        monitoring.upsertDrainageParam(code(), "科室专用显示名");
        String query = """
            SELECT jsonb_build_array(xmin::text, name, name_en)::text
            FROM monitoring_params WHERE code = ?
            """;
        String configured = jdbc.queryForObject(query, String.class, code());
        assertThat(configured).contains("科室专用显示名");
        assertThat(add(DRAINAGE).getRt().getCode()).isZero();
        assertThat(jdbc.queryForObject(query, String.class, code())).isEqualTo(configured);
        monitoring.upsertDrainageParam(code(), "配置修改后的名称");
        assertThat(jdbc.queryForObject(query, String.class, code())).contains("配置修改后的名称");
    }

    @Test
    void statusCannotPassRemovalCommittedWhileWaitingForPatientLock() throws Exception {
        long id = add(TYPE).getId();
        LocalDateTime at = TIME.plusHours(1);
        int result = whileWaiting(LockKeys.patientTubeRecord(PID), () -> mark(id, at, STATUS),
            () -> jdbc.update("UPDATE patient_tube_records SET removed_at = ? WHERE id = ?",
                at, id));
        assertThat(result).isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
        assertThat(mark(id, TIME.minusSeconds(1), STATUS))
            .isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
        assertThat(mark(id, TIME, STATUS)).isZero();
        assertThat(mark(id, at.minusNanos(1_000), STATUS)).isZero();
    }

    @Test
    void insertRechecksDepartmentAndDrainageLockWhenMetadataChangesDuringWait() throws Exception {
        int changed = whileWaiting(LockKeys.tubeType(DEPT), () -> add(TYPE).getRt().getCode(),
            () -> jdbc.update("UPDATE tube_types SET type = ? WHERE id = ?",
                config.getTube().getDrainageTubeType(), TYPE));
        assertThat(changed).isZero();
        assertThat(hasParam()).isTrue();
        List<String> xids = jdbc.queryForList("""
            SELECT xmin::text FROM app_transaction_locks WHERE resource_key IN (?, ?)
            UNION ALL SELECT xmin::text FROM monitoring_params WHERE code = ?
            UNION ALL SELECT xmin::text FROM patient_tube_records WHERE pid = ?
            """, String.class, LockKeys.patientTubeRecord(PID), LockKeys.patientSnapshot(PID),
            code(), PID);
        assertThat(xids).hasSize(4).containsOnly(xids.getFirst());
    }

    @Test
    void patientTransferDuringWaitCannotUseTheOriginalDepartmentType() throws Exception {
        int result = whileWaiting(LockKeys.tubeType(DEPT), () -> add(TYPE).getRt().getCode(),
            () -> jdbc.update("UPDATE patient_records SET dept_id = 'pt-other' WHERE id = ?", PID));
        assertThat(result).isEqualTo(StatusCode.TUBE_TYPE_ID_NOT_MATCH_VALUE);
        assertThat(records()).isZero();
    }

    @Test
    void timeEditsRemovalAndReplacementCannotDisplaceExistingMaintenance() {
        long id = add(TYPE).getId();
        LocalDateTime at = TIME.plusHours(1);
        seedSnapshot(TIME);
        assertThat(mark(id, at, STATUS)).isZero();
        String before = snapshotState();
        GenericResp delayed = service.updatePatientTubeAttr(ProtoUtils.protoToJson(
            UpdatePatientTubeAttrReq.newBuilder().setPatientTubeRecordId(id)
                .setInsertedAtIso8601(iso(at.plusSeconds(1))).setNote("不可写入").build()));
        GenericResp removed = service.removePatientTube(ProtoUtils.protoToJson(
            RemovePatientTubeReq.newBuilder().setPatientTubeRecordId(id)
                .setRemovedAtIso8601(iso(at)).build()));
        NewPatientTubeResp replaced = service.replacePatientTube(ProtoUtils.protoToJson(
            ReplacePatientTubeReq.newBuilder().setReplacedTubeRecordId(id)
                .setRemovedAtIso8601(iso(at)).setNewTubeTypeId(TYPE).build()));
        for (ReturnCode result : List.of(delayed.getRt(), removed.getRt(), replaced.getRt())) {
            assertThat(result.getCode()).isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
            assertThat(result.getMsg()).contains("请先核对维护记录和管段时间");
        }
        assertThat(snapshotState()).isEqualTo(before);
        assertThat(records()).isOne();
        assertThat(jdbc.queryForObject("""
            SELECT inserted_at = ? AND removed_at IS NULL AND note = ''
            FROM patient_tube_records WHERE id = ?
            """, Boolean.class, TIME, id)).isTrue();
        assertThat(service.updatePatientTubeAttr(ProtoUtils.protoToJson(
            UpdatePatientTubeAttrReq.newBuilder().setPatientTubeRecordId(id)
                .setInsertedAtIso8601(iso(at)).build())).getRt().getCode()).isZero();
    }

    @Test
    void distinctStatusTimesRoundTripThroughPageAndDeletion() {
        long id = add(TYPE).getId();
        LocalDateTime precise = TIME.plusSeconds(5).plusNanos(123_000);
        assertThat(mark(id, TIME, STATUS)).isZero();
        assertThat(mark(id, precise, STATUS, STATUS + 1)).isZero();
        GetPatientTubeStatusReq.Builder request = GetPatientTubeStatusReq.newBuilder()
            .setPatientTubeRecordId(id)
            .setQueryStartIso8601(iso(TIME)).setQueryEndIso8601(iso(precise))
            .setPageSize(1).setPageIndex(1);
        GetPatientTubeStatusResp first = service.getPatientTubeStatus(
            ProtoUtils.protoToJson(request.build()));
        assertThat(first.getNumRows()).isEqualTo(2);
        assertThat(first.getTimeStatusCount()).isOne();
        assertThat(first.getTimeStatus(0).getStatusCount()).isEqualTo(2);
        String actual = first.getTimeStatus(0).getRecordedAtIso8601();
        assertThat(TimeUtils.fromIso8601String(actual, "UTC")).isEqualTo(precise);
        GetPatientTubeStatusResp beyond = service.getPatientTubeStatus(
            ProtoUtils.protoToJson(request.setPageIndex(3).build()));
        assertThat(beyond.getTimeStatusCount()).isZero();
        assertThat(beyond.getNumRows()).isEqualTo(2);
        assertThat(service.deletePatientTubeStatus(ProtoUtils.protoToJson(
            DeletePatientTubeStatusReq.newBuilder().setPatientTubeRecordId(id)
                .setRecordedAtIso8601(actual).build())).getRt().getCode()).isZero();
        GetPatientTubeStatusResp after = service.getPatientTubeStatus(
            ProtoUtils.protoToJson(request.setPageIndex(1).build()));
        assertThat(after.getNumRows()).isOne();
        assertThat(after.getTimeStatus(0).getRecordedAtIso8601())
            .isEqualTo(TimeUtils.toIso8601String(TIME, config.getZoneId()));
    }

    @Test
    void statusBeforeMonitoringStartAffectsOnlyThePreviousSnapshot() {
        long id = add(TYPE).getId();
        for (int i = 0; i < 3; i++) seedSnapshot(TIME.plusDays(i));
        assertThat(mark(id, TIME.withHour(22), STATUS)).isZero();
        assertThat(jdbc.queryForList("""
            SELECT last_modified_at IS NOT NULL FROM patient_snapshots
            WHERE pid = ? ORDER BY statistics_date
            """, Boolean.class, PID)).containsExactly(true, false, false);
    }

    @Test
    void statusChecksTheEntireBatchAndPreservesDeletionAuditOnReplay() throws Exception {
        long id = add(TYPE).getId();
        assertThat(mark(id, TIME, STATUS, STATUS))
            .isEqualTo(StatusCode.PATIENT_TUBE_STATUS_EXIST_VALUE);
        assertThat(mark(id, TIME, STATUS, STATUS + 20))
            .isEqualTo(StatusCode.TUBE_TYPE_STATUS_NOT_EXIST_VALUE);
        assertThat(race(() -> mark(id, TIME, STATUS, STATUS + 1)))
            .containsExactlyInAnyOrder(0, StatusCode.PATIENT_TUBE_STATUS_EXIST_VALUE);
        String request = ProtoUtils.protoToJson(DeletePatientTubeStatusReq.newBuilder()
            .setPatientTubeRecordId(id).setRecordedAtIso8601(iso(TIME)).build());
        assertThat(service.deletePatientTubeStatus(request).getRt().getCode()).isZero();
        List<String> deleted = audit(id);
        assertThat(deleted).hasSize(2);
        assertThat(service.deletePatientTubeStatus(request).getRt().getCode()).isZero();
        assertThat(audit(id)).isEqualTo(deleted);
        assertThat(mark(id, TIME, STATUS)).isZero();
        assertThat(service.deletePatientTubeStatus(request).getRt().getCode()).isZero();
        assertThat(audit(id)).hasSize(3).startsWith(deleted.get(0), deleted.get(1));
    }

    @Test
    void drainageDictionaryAndSnapshotRollBackWithFailedInsert() {
        seedSnapshot(TIME);
        String before = snapshotState();
        IllegalStateException failure = new IllegalStateException("管路写后故障");
        doAnswer(call -> {
            call.callRealMethod();
            // 使用 JDBC 在提交前核对 ORM 的待写入项，然后抛错验证整笔事务回滚。
            entityManager.flush();
            assertThat(hasParam()).isTrue();
            assertThat(records()).isOne();
            assertThat(jdbc.queryForObject("""
                SELECT last_modified_at IS NOT NULL
                FROM patient_snapshots WHERE pid = ?
                """, Boolean.class, PID)).isTrue();
            throw failure;
        }).when(snapshots).markMonitoringIntervals(
            eq(Kind.TUBE_RECORD), eq(PID), any(), any(), any());
        assertThatThrownBy(() -> add(DRAINAGE)).isSameAs(failure);
        assertThat(hasParam()).isFalse();
        assertThat(records()).isZero();
        assertThat(snapshotState()).isEqualTo(before);
    }

    @Test
    void attributeOwnershipAndDeletionAreCheckedForTheWholeBatch() {
        long id = add(DRAINAGE).getId();
        UpdatePatientTubeAttrReq.Builder update = UpdatePatientTubeAttrReq.newBuilder()
            .setPatientTubeRecordId(id).setNote("不可写入").addAttrs(attr(ATTR, "错误归属"));
        String request = ProtoUtils.protoToJson(update.build());
        assertThat(service.updatePatientTubeAttr(request).getRt().getCode())
            .isEqualTo(StatusCode.TUBE_TYPE_ATTRIBUTE_ID_NOT_MATCH_VALUE);
        jdbc.update("UPDATE tube_type_attributes SET is_deleted = true WHERE id = ?", ATTR);
        assertThat(service.updatePatientTubeAttr(request).getRt().getCode())
            .isEqualTo(StatusCode.TUBE_TYPE_ATTRIBUTE_NOT_EXIST_VALUE);
        assertThat(service.updatePatientTubeAttr(ProtoUtils.protoToJson(
            update.addAttrs(attr(ATTR, "重复")).build())).getRt().getCode())
            .isEqualTo(StatusCode.TUBE_TYPE_ATTRIBUTE_EXIST_VALUE);
        assertThat(jdbc.queryForObject("SELECT note FROM patient_tube_records WHERE id = ?",
            String.class, id)).isEmpty();
    }

    @Test
    void attributesAndHeaderRollBackAfterTheSecondAttributeFails() {
        long id = add(TYPE).getId();
        String request = ProtoUtils.protoToJson(UpdatePatientTubeAttrReq.newBuilder()
            .setPatientTubeRecordId(id).setNote("不应提交")
            .addAttrs(attr(ATTR, "第一个")).addAttrs(attr(ATTR + 1, "a".repeat(256))).build());
        assertThatThrownBy(() -> service.updatePatientTubeAttr(request))
            .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_tube_attrs WHERE patient_tube_record_id = ?
            """, Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT note FROM patient_tube_records WHERE id = ?",
            String.class, id)).isEmpty();
    }

    @Test
    void changesInvalidateIntervalDaysAndOutOfRangeStatusDays() {
        long id = add(TYPE).getId();
        LocalDateTime end = TIME.plusDays(2);
        String remove = ProtoUtils.protoToJson(RemovePatientTubeReq.newBuilder()
            .setPatientTubeRecordId(id).setRemovedAtIso8601(iso(end)).build());
        assertThat(service.removePatientTube(remove).getRt().getCode()).isZero();
        jdbc.update("""
            INSERT INTO patient_tube_status_records
              (patient_tube_record_id, tube_status_id, value, recorded_by, recorded_at, is_deleted)
            VALUES (?, ?, '继续维护', 'earlier', ?, false)
            """, id, STATUS, TIME.plusDays(4));
        for (int i = 0; i < 6; i++) seedSnapshot(TIME.plusDays(i));
        String request = ProtoUtils.protoToJson(UpdatePatientTubeAttrReq.newBuilder()
            .setPatientTubeRecordId(id).addAttrs(attr(ATTR, "管段属性")).build());
        assertThat(service.updatePatientTubeAttr(request).getRt().getCode()).isZero();
        assertThat(jdbc.queryForList("""
            SELECT last_modified_at IS NOT NULL FROM patient_snapshots
            WHERE pid = ? ORDER BY statistics_date
            """, Boolean.class, PID)).containsExactly(true, true, true, false, true, false);
        String state = snapshotState();
        assertThat(service.updatePatientTubeAttr(request).getRt().getCode()).isZero();
        assertThat(snapshotState()).isEqualTo(state);
        String shrink = ProtoUtils.protoToJson(UpdatePatientTubeAttrReq.newBuilder()
            .setPatientTubeRecordId(id).setRemovedAtIso8601(iso(end.minusDays(1))).build());
        assertThat(service.updatePatientTubeAttr(shrink).getRt().getCode()).isZero();
        assertThat(jdbc.queryForObject("""
            SELECT recorded_at FROM patient_tube_status_records
            WHERE patient_tube_record_id = ? AND NOT is_deleted
            """, LocalDateTime.class, id)).isEqualTo(TIME.plusDays(4));
    }

    private List<Integer> race(Callable<Integer> action) throws Exception {
        List<String> keys = List.of(LockKeys.patientTubeRecord(PID));
        List<Future<Integer>> tasks = locks.execute(keys, () -> {
            int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            List<Future<Integer>> requests = List.of(pool.submit(action), pool.submit(action));
            blocked(holder);
            return requests;
        });
        return List.of(tasks.get(0).get(15, TimeUnit.SECONDS),
            tasks.get(1).get(15, TimeUnit.SECONDS));
    }

    private int whileWaiting(String key, Callable<Integer> action, Runnable update)
        throws Exception {
        Future<Integer> pending = locks.execute(List.of(key), () -> {
            int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            Future<Integer> request = pool.submit(action);
            blocked(holder);
            update.run();
            return request;
        });
        return pending.get(15, TimeUnit.SECONDS);
    }

    private void blocked(int holder) {
        await().atMost(12, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                    AND query LIKE '%app_transaction_locks%' AND ? = ANY(pg_blocking_pids(pid)))
            """, Boolean.class, holder));
    }

    private PatientSnapshotPB day(int offset) {
        LocalDate date = TimeUtils.getLocalDateTimeFromUtc(TIME, config.getZoneId())
            .toLocalDate().plusDays(offset);
        Pair<ReturnCode, List<PatientSnapshotPB>> result = snapshots.get(PID, List.of(date), false);
        assertThat(result.getFirst().getCode()).isZero();
        PatientSnapshotPB snapshot = result.getSecond().getFirst();
        // 每次都从干净的缓存验证下一次修改，避免同秒内的保守刷新掩盖漏标。
        if (!snapshot.getTubeRecordLmaIso8601().isEmpty()) {
            jdbc.update("UPDATE patient_snapshots SET payload = ? WHERE pid = ? "
                + "AND statistics_date = ?", ProtoUtils.encodePatientSnapshot(
                    snapshot.toBuilder().clearTubeRecordLmaIso8601().build()), PID, date);
        }
        return snapshot;
    }

    private void seedSnapshot(LocalDateTime time) {
        jdbc.update("""
            INSERT INTO patient_snapshots (pid, statistics_date) VALUES (?, ?)
            ON CONFLICT (pid, statistics_date) DO NOTHING
            """, PID, TimeUtils.getLocalDateTimeFromUtc(time, config.getZoneId()).toLocalDate());
    }

    private String snapshotState() {
        return jdbc.queryForObject("""
            SELECT jsonb_agg(row(s.xmin::text, s) ORDER BY statistics_date)::text
            FROM patient_snapshots s WHERE pid = ?
            """, String.class, PID);
    }

    private List<String> audit(long id) {
        return jdbc.queryForList("""
            SELECT jsonb_build_array(xmin::text, deleted_by, deleted_at)::text
            FROM patient_tube_status_records
            WHERE patient_tube_record_id = ? AND is_deleted ORDER BY id
            """, String.class, id);
    }

    private int records() {
        return jdbc.queryForObject("SELECT count(*) FROM patient_tube_records WHERE pid = ?",
            Integer.class, PID);
    }

    private String code() {
        return DrainageParamCode.getMonitoringParamCode(
            config.getTube().getDrainageTubeType(), NAME);
    }

    private boolean hasParam() {
        return jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM monitoring_params WHERE code = ?)",
            Boolean.class, code());
    }

    private NewPatientTubeResp add(int type) {
        return service.newPatientTube(ProtoUtils.protoToJson(NewPatientTubeReq.newBuilder()
            .setPid(PID).setTubeTypeId(type).setTubeName(NAME).setInsertedAtIso8601(iso(TIME))
            .build()));
    }

    private int mark(long id, LocalDateTime time, int... items) {
        TubeTimeStatusValListPB.Builder batch = TubeTimeStatusValListPB.newBuilder()
            .setRecordedAtIso8601(iso(time));
        for (int item : items) {
            batch.addStatusBuilder().setTubeStatusId(item).setValue("正常");
        }
        return service.newPatientTubeStatus(ProtoUtils.protoToJson(
            NewPatientTubeStatusReq.newBuilder().setPatientTubeRecordId(id)
                .setTimeStatus(batch).build())).getRt().getCode();
    }

    private TubeAttributePB attr(int id, String value) {
        return TubeAttributePB.newBuilder().setTubeAttrId(id).setValue(value).build();
    }

    private String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    private static final long PID = 9_316_104L;
    private static final int TYPE = 9_316_104;
    private static final int DRAINAGE = TYPE + 1;
    private static final int ATTR = TYPE;
    private static final int STATUS = TYPE;
    private static final String NAME = "testPTsegment";
    private static final String DEPT = "pt-segment-test";
    private static final LocalDateTime TIME = LocalDateTime.of(2025, 2, 14, 4, 0);
    private final ExecutorService pool = new DelegatingSecurityContextExecutorService(
        Executors.newFixedThreadPool(2));
    @Autowired private PatientTubeService service;
    @Autowired private PatientDrainageReader drainage;
    @Autowired private TubeService metadata;
    @Autowired private LockExecutor locks;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private Config config;
    @Autowired private MonMetaService monitoring;
    @SpyBean private SnapshotService snapshots;
}
