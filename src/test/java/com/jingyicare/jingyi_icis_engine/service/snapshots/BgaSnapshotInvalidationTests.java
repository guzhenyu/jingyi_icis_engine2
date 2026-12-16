package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.BgaService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaSnapshotInvalidationTests extends TestsBase {
    @BeforeEach
    void prepare() {
        pid = jdbc.queryForObject("INSERT INTO patient_records (dept_id) VALUES (?) RETURNING id",
            Long.class, DEPT);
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
        jdbc.update("DELETE FROM patient_nursing_reports WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
            LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid));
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
    void failedSnapshotWriteRollsBackDeletionOfHeaderDetailsAndReportInvalidation() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        LocalDateTime time = utc(DAY, 9).plusSeconds(3);
        long id = jdbc.queryForObject("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at, is_deleted)
            VALUES (?, ?, 1, ?, ?, false) RETURNING id
            """, Long.class, pid, DEPT, time, time);
        jdbc.update("""
            INSERT INTO patient_bga_record_details
                (record_id, monitoring_param_code, param_value, param_value_str,
                 modified_at, is_deleted)
            VALUES (?, 'BE', '', '0', ?, false)
            """, id, time);
        jdbc.update("""
            INSERT INTO patient_nursing_reports
                (pid, effective_time_midnight, last_processed_at, latest_data_time)
            VALUES (?, ?, ?, ?)
            """, pid, utc(DAY, 0), time, time);
        String request = "{\"id\":\"" + id + "\"}";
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

        assertThat(bga.deletePatientBgaRecord(request).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(jdbc.queryForObject("""
            SELECT r.is_deleted AND d.is_deleted AND n.latest_data_time > ?
            FROM patient_bga_records r JOIN patient_bga_record_details d ON d.record_id = r.id
            JOIN patient_nursing_reports n ON n.pid = r.pid WHERE r.id = ?
            """, Boolean.class, time, id)).isTrue();
        assertThat(rows()).singleElement().satisfies(row ->
            assertThat(ProtoUtils.decodePatientSnapshot(row.getPayload())
                .getBgaRecordLmaIso8601()).isNotBlank());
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

    private static final String DEPT = "snapshot-bga";
    private static final LocalDate DAY = LocalDate.of(2025, 6, 10);
    private static final LocalDateTime NOW = LocalDateTime.of(2025, 6, 12, 10, 11, 12);
    @Autowired private Config config;
    @Autowired private BgaService bga;
    @Autowired private SnapshotService service;
    @Autowired private PatientSnapshotRepository snapshots;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    private long pid;
}
