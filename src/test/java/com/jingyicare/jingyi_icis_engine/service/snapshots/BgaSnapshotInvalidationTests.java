package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReviewPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveBgaSyncSourceReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaSyncSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.BgaService;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaSourceService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaSnapshotInvalidationTests extends TestsBase {
    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time) VALUES (?, ?) RETURNING id
            """, Long.class, DEPT, utc(DAY.minusDays(2), 0));
        jdbc.update("""
            INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
            VALUES (?, '血气快照测试', ?, 0, 1)
            """, CODE, ProtoUtils.encodeValueMeta(ValueMetaTestUtils.newValueMetaFloat(2, true)));
        shift(DAY.minusDays(2), 8);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbc.update("""
            DELETE FROM patient_bga_record_details WHERE record_id IN (
                SELECT id FROM patient_bga_records WHERE pid = ?
            )
            """, pid);
        jdbc.update("DELETE FROM patient_bga_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_nursing_reports WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM bga_params WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM monitoring_params WHERE code = ?", CODE);
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?, ?)",
            LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid),
            LockKeys.medicationOrderGroup(pid), LockKeys.bgaParam(DEPT),
            LockKeys.bgaSyncSource(DEPT));
    }

    @Test
    void marksOnlyMonitoringDaysAndPreservesCachedValuesAndRefreshTimes() {
        LocalDate previous = DAY.minusDays(1);
        LocalDateTime savedAt = utc(previous, 12);
        PatientSnapshotPB before = PatientSnapshotPB.newBuilder()
            .setPid(pid).setStatisticsDate(previous.toString())
            .setLisItemSaIso8601("2025-06-08T23:00:00Z")
            .addBgaRecords(PatientBgaRecordPB.newBuilder().setId(41).setPid(pid))
            .setBgaRecordSaIso8601(TimeUtils.toIso8601StringWithSeconds(savedAt, "UTC"))
            .build();
        snapshots.save(PatientSnapshot.builder().pid(pid).statisticsDate(previous)
            .snapshotAt(savedAt).payload(ProtoUtils.encodePatientSnapshot(before)).build());
        Change point = new Change(pid, utc(DAY, 7));
        assertThatThrownBy(() -> service.markModified(Kind.BGA_RECORD, List.of(point), NOW))
            .isInstanceOf(IllegalStateException.class);

        // 07:00 在前一监测日，却属于当天的出入量日。
        mark(point, point);
        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.getStatisticsDate()).isEqualTo(previous);
            assertThat(row.getSnapshotAt()).isEqualTo(savedAt);
            assertThat(row.getLastModifiedAt()).isEqualTo(NOW);
            assertThat(ProtoUtils.decodePatientSnapshot(row.getPayload())).isEqualTo(
                before.toBuilder().setBgaRecordLmaIso8601("2025-06-12T10:11:12Z").build());
        });
    }

    @Test
    void marksBothOverlappingDaysButNeitherTheGapNorAnUnrelatedBalanceDay() {
        // 监测日从 08:00 提前到 06:00，次日推迟至 10:00。
        shift(DAY, 6);
        shift(DAY.plusDays(1), 10);
        Change overlap = new Change(pid, utc(DAY, 7));
        Change gap = new Change(pid, utc(DAY.plusDays(1), 7));
        mark(overlap, gap, overlap);
        List<PatientSnapshot> marked = rows();
        assertThat(marked).extracting(PatientSnapshot::getStatisticsDate)
            .containsExactlyInAnyOrder(DAY.minusDays(1), DAY);
        for (PatientSnapshot row : marked) {
            PatientSnapshotPB stored = ProtoUtils.decodePatientSnapshot(row.getPayload());
            assertThat(stored.getBgaRecordLmaIso8601()).isEqualTo("2025-06-12T10:11:12Z");
            assertThat(stored.getBgaRecordSaIso8601()).isEmpty();
            assertThat(stored.getBgaRecordsList()).isEmpty();
            assertThat(row.getSnapshotAt()).isNull();
        }
    }

    @Test
    void movingAcrossMonitoringDaysRefreshesOnlyTheOldAndNewDays() {
        jdbc.update("""
            INSERT INTO bga_params (dept_id, monitoring_param_code, display_order,
                enabled, is_deleted, modified_at) VALUES (?, ?, 1, true, false, ?)
            """, DEPT, CODE, NOW);
        LocalDate oldDay = DAY.minusDays(1);
        LocalDate newDay = DAY.plusDays(1);
        // 当天 07:59 属于前一监测日，次日 08:00 属于次日。中间日不应被标记。
        LocalDateTime start = utc(DAY, 7).plusMinutes(59);
        LocalDateTime end = utc(newDay, 8);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(NOW);
            List<PatientSnapshotPB> before = get(oldDay, DAY, newDay);
            PatientSnapshotPB untouched = before.get(1);

            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(1));
            AddPatientBgaRecordResp added = bga.addPatientBgaRecord(manual(0, start, 7.4f, ""));
            assertThat(added.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertMarked(before.getFirst(), NOW.plusSeconds(1));
            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(2));
            PatientSnapshotPB original = get(oldDay).getFirst();
            assertThat(original.getBgaRecordsList()).singleElement().satisfies(row -> {
                assertThat(row.getId()).isEqualTo(added.getId());
                assertThat(row.getBgaResult(0).getValue().getFloatVal()).isEqualTo(7.4f);
            });

            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(3));
            String version = page(start, false).getReviewVersionOrThrow(added.getId());
            String move = manual(added.getId(), end, 0, version);
            assertThat(bga.updatePatientBgaRecord(move).getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);
            assertMarked(original, NOW.plusSeconds(3));
            assertMarked(before.getLast(), NOW.plusSeconds(3));
            assertThat(stored(DAY)).isEqualTo(untouched);

            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(4));
            List<PatientSnapshotPB> after = get(oldDay, DAY, newDay);
            assertThat(after.getFirst().getBgaRecordsList()).isEmpty();
            assertThat(after.get(1)).isEqualTo(untouched);
            assertThat(after.getLast().getBgaRecordsList()).singleElement().satisfies(row -> {
                assertThat(row.getId()).isEqualTo(added.getId());
                assertThat(row.getEffectiveTimeIso8601())
                    .isEqualTo(TimeUtils.toIso8601String(end, "UTC"));
                assertThat(row.getBgaResult(0).hasValue()).isTrue();
                assertThat(row.getBgaResult(0).getValue().getFloatVal()).isZero();
            });
        }
    }

    @Test
    void backfillReviewAndSourceCorrectionRefreshSavedMetadataAndValues() {
        LocalDateTime time = utc(DAY, 9).plusSeconds(3);
        long id = unrecordedResult(time);
        jdbc.update("""
            INSERT INTO bga_params (dept_id, monitoring_param_code, display_order,
                enabled, is_deleted, modified_at) VALUES (?, ?, 1, true, false, ?)
            """, DEPT, CODE, time);
        SaveBgaSyncSourceReq source = SaveBgaSyncSourceReq.newBuilder().setDeptId(DEPT)
            .setSource(BgaSyncSourcePB.newBuilder().setFromLis(false).setCategoryId(1)).build();
        assertThat(sources.saveBgaSyncSource(ProtoUtils.protoToJson(source)).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        String value = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(7.4f)).build());
        jdbc.update("""
            INSERT INTO patient_monitoring_records (pid, dept_id, monitoring_param_code,
                effective_time, modified_at, param_value, param_value_str, source, is_deleted)
            VALUES (?, ?, ?, ?, ?, ?, '07.400', 'manual', false)
            """, pid, DEPT, CODE, time.plusSeconds(30), time, value);

        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            // 快照只读已保存的血气，既不补录也不自动导入观察记录中的更正值。
            clock.when(TimeUtils::getNowUtc).thenReturn(NOW);
            PatientSnapshotPB original = get(DAY).getFirst();
            PatientBgaRecordPB old = original.getBgaRecords(0);
            assertThat(old.getRecordedBy()).isEmpty();
            assertThat(old.getRecordedAtIso8601()).isEmpty();
            assertThat(old.getBgaResult(0).getValueStr()).isEqualTo("0.00");

            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(1));
            GetPatientBgaRecordsResp page = page(time, false);
            assertMarked(original, NOW.plusSeconds(1));
            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(2));
            PatientSnapshotPB filled = get(DAY).getFirst();
            PatientBgaRecordPB recorded = filled.getBgaRecords(0);
            assertThat(recorded.getRecordedBy()).isNotBlank()
                .isEqualTo(page.getRecord(0).getRecordedBy());
            assertThat(recorded.getRecordedAtIso8601())
                .isEqualTo(TimeUtils.toIso8601StringWithNanos(NOW.plusSeconds(1), "UTC"));

            // 审核发生在上次刷新同一秒内。LMA 等于 SA 时仍须重读。
            LocalDateTime reviewAt = NOW.plusSeconds(2).plusNanos(456_789_000);
            clock.when(TimeUtils::getNowUtc).thenReturn(reviewAt);
            String reviewed = TimeUtils.toIso8601StringWithNanos(reviewAt, "UTC");
            ReviewPatientBgaRecordsReq request = ReviewPatientBgaRecordsReq.newBuilder()
                .addId(id).putExpectedVersion(id, page.getReviewVersionOrThrow(id))
                .setReviewTimeIso8601(reviewed).build();
            assertThat(bga.reviewPatientBgaRecords(ProtoUtils.protoToJson(request))
                .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertMarked(filled, reviewAt);
            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(3));
            PatientSnapshotPB signed = get(DAY).getFirst();
            assertThat(signed.getBgaRecords(0).getReviewedBy()).isEqualTo(recorded.getRecordedBy());
            assertThat(signed.getBgaRecords(0).getReviewedAtIso8601()).isEqualTo(reviewed);

            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(4));
            page(time, true);
            assertMarked(signed, NOW.plusSeconds(4));
            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(5));
            PatientSnapshotPB corrected = get(DAY).getFirst();
            assertThat(corrected.getBgaRecordsList()).singleElement().satisfies(row -> {
                assertThat(row.getId()).isEqualTo(id);
                assertThat(row.getRecordedAtIso8601()).isEqualTo(recorded.getRecordedAtIso8601());
                assertThat(row.getReviewedAtIso8601()).isEmpty();
                assertThat(row.getReviewedBy()).isEmpty();
                assertThat(row.getBgaResult(0).getValueStr()).isEqualTo("07.400");
                assertThat(row.getBgaResult(0).getValue().getFloatVal()).isEqualTo(7.4f);
            });
            clock.when(TimeUtils::getNowUtc).thenReturn(NOW.plusSeconds(6));
            page(time, true);
            assertThat(stored(DAY)).isEqualTo(corrected);
        }
    }

    @Test
    void failedSnapshotWriteRollsBackDeletionOfHeaderDetailsAndReportInvalidation() {
        LocalDateTime time = utc(DAY, 9).plusSeconds(3);
        long id = unrecordedResult(time);
        jdbc.update("""
            INSERT INTO patient_nursing_reports
                (pid, effective_time_midnight, last_processed_at, latest_data_time)
            VALUES (?, ?, ?, ?)
            """, pid, utc(DAY, 0), time, time);
        // 只取版本，避免首次查询补录干扰删除回滚验证。
        jdbc.update("UPDATE patient_bga_records SET recorded_by = 'author' WHERE id = ?", id);
        String request = ProtoUtils.protoToJson(DeletePatientBgaRecordReq.newBuilder()
            .setId(id).setExpectedVersion(page(time, false).getReviewVersionOrThrow(id)).build());
        String state = sourceAndReport();
        jdbc.execute("""
            ALTER TABLE patient_snapshots ADD CONSTRAINT reject_bga_mark
            CHECK (pid <> %d OR last_modified_at IS NULL)
            """.formatted(pid));
        try {
            assertThatThrownBy(() -> bga.deletePatientBgaRecord(request))
                .hasStackTraceContaining("reject_bga_mark");
            assertThat(sourceAndReport()).isEqualTo(state);
            assertThat(rows()).isEmpty();
        } finally {
            jdbc.execute("ALTER TABLE patient_snapshots DROP CONSTRAINT reject_bga_mark");
        }

        assertThat(get(DAY).getFirst().getBgaRecords(0).getId()).isEqualTo(id);
        assertThat(bga.deletePatientBgaRecord(request).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(jdbc.queryForObject("""
            SELECT r.is_deleted AND d.is_deleted AND n.latest_data_time > ?
            FROM patient_bga_records r JOIN patient_bga_record_details d ON d.record_id = r.id
            JOIN patient_nursing_reports n ON n.pid = r.pid WHERE r.id = ?
            """, Boolean.class, time, id)).isTrue();
        assertThat(stored(DAY).getBgaRecordLmaIso8601()).isNotBlank();
        assertThat(get(DAY).getFirst().getBgaRecordsList()).isEmpty();
    }

    private List<PatientSnapshotPB> get(LocalDate... dates) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result = service.get(pid, List.of(dates), false);
        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return result.getSecond();
    }

    private PatientSnapshotPB stored(LocalDate date) {
        return ProtoUtils.decodePatientSnapshot(jdbc.queryForObject("""
            SELECT payload FROM patient_snapshots WHERE pid = ? AND statistics_date = ?
            """, String.class, pid, date));
    }

    private void assertMarked(PatientSnapshotPB previous, LocalDateTime changed) {
        assertThat(stored(LocalDate.parse(previous.getStatisticsDate()))).isEqualTo(
            previous.toBuilder().setBgaRecordLmaIso8601(
                TimeUtils.toIso8601StringWithSeconds(changed, "UTC")).build());
    }

    private String manual(long id, LocalDateTime time, float value, String version) {
        PatientBgaRecordPB record = PatientBgaRecordPB.newBuilder()
            .setPid(pid).setId(id).setBgaCategoryId(1)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601String(time, "UTC"))
            .addBgaResult(BgaResultPB.newBuilder().setParamCode(CODE)
                .setValue(GenericValuePB.newBuilder().setFloatVal(value))).build();
        return ProtoUtils.protoToJson(AddPatientBgaRecordReq.newBuilder().setRecord(record)
            .setExpectedVersion(version).build());
    }

    private GetPatientBgaRecordsResp page(LocalDateTime time, boolean sync) {
        String iso = TimeUtils.toIso8601String(time, "UTC");
        GetPatientBgaRecordsResp result = bga.getPatientBgaRecords(ProtoUtils.protoToJson(
            GetPatientBgaRecordsReq.newBuilder().setPid(pid).setForceSync(sync)
                .setQueryStartIso8601(iso).setQueryEndIso8601(iso).build()));
        assertThat(result.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return result;
    }

    private long unrecordedResult(LocalDateTime time) {
        long id = jdbc.queryForObject("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at, from_monitoring,
                 is_deleted)
            VALUES (?, ?, 1, ?, ?, true, false) RETURNING id
            """, Long.class, pid, DEPT, time, time);
        jdbc.update("""
            INSERT INTO patient_bga_record_details
                (record_id, monitoring_param_code, param_value, param_value_str,
                 modified_at, is_deleted)
            VALUES (?, ?, '', '0.00', ?, false)
            """, id, CODE, time);
        return id;
    }

    private String sourceAndReport() {
        return jdbc.queryForObject("""
            SELECT jsonb_build_array(r, d, n)::text
            FROM patient_bga_records r JOIN patient_bga_record_details d ON d.record_id = r.id
            JOIN patient_nursing_reports n ON n.pid = r.pid WHERE r.pid = ?
            """, String.class, pid);
    }

    private void shift(LocalDate day, int monitoringHour) {
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 6, ?, ?, ?, false)
            """, DEPT, monitoringHour, utc(day, 0), NOW);
    }

    private LocalDateTime utc(LocalDate day, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(day.atTime(hour, 0), config.getZoneId());
    }

    private void mark(Change... changed) {
        locks.execute(List.of(LockKeys.patientSnapshot(pid)), () -> {
            service.markModified(Kind.BGA_RECORD, List.of(changed), NOW);
            return null;
        });
    }

    private List<PatientSnapshot> rows() {
        return snapshots.findByPidAndStatisticsDateIn(pid,
            List.of(DAY.minusDays(1), DAY, DAY.plusDays(1)));
    }

    private static final String DEPT = "snapshot-bga-write";
    private static final String CODE = "snapshot-bga-write-ph";
    private static final LocalDate DAY = LocalDate.of(2025, 6, 10);
    private static final LocalDateTime NOW = LocalDateTime.of(2025, 6, 12, 10, 11, 12);
    @Autowired private Config config;
    @Autowired private BgaService bga;
    @Autowired private BgaSourceService sources;
    @Autowired private SnapshotService service;
    @Autowired private PatientSnapshotRepository snapshots;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    private long pid;
}
