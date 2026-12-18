package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReviewVersion;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaSnapshotTests extends TestsBase {
    @BeforeEach
    void prepare() {
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time) VALUES (?, ?) RETURNING id
            """, Long.class, DEPT, utc(DAY.minusDays(5), 0));
        shift(DAY.minusDays(5), 8);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("""
            DELETE FROM patient_bga_record_details WHERE record_id IN (
                SELECT id FROM patient_bga_records WHERE pid = ?)
            """, pid);
        jdbc.update("DELETE FROM patient_bga_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
            LockKeys.patientSnapshot(pid),
            LockKeys.medicationOrderGroup(pid));
    }

    @Test
    void batchesOverlapsGapsEmptyDaysAndConflictsThenHitsWithoutReadingOrWriting() {
        LocalDate before = DAY.minusDays(1);
        LocalDate after = DAY.plusDays(1);
        LocalDate later = DAY.plusDays(4);
        shift(DAY, 6);
        shift(after, 10);
        long first = record(utc(DAY, 6));
        long second = record(utc(DAY, 6).plusSeconds(59).plusNanos(999_999_000));
        long boundary = record(utc(DAY, 8));
        record(utc(after, 6));
        record(utc(after, 9));
        record(utc(after.plusDays(1), 11));
        long last = record(utc(later, 10));

        List<PatientSnapshotPB> cold = read(1, false, later, DAY, before, DAY, after);
        assertThat(cold).extracting(PatientSnapshotPB::getStatisticsDate)
            .containsExactly(before.toString(), DAY.toString(), after.toString(), later.toString());
        assertThat(cold).allSatisfy(day -> assertThat(day.getBgaRecordSaIso8601()).isNotBlank());
        assertIds(cold.getFirst(), first, second);
        assertIds(cold.get(1), first, second, boundary);
        assertIds(cold.get(2));
        assertIds(cold.getLast(), last);
        assertThat(cold.getFirst().getBgaRecordsList())
            .extracting(PatientBgaRecordPB::getEffectiveTimeIso8601)
            .containsOnly(TimeUtils.toIso8601String(utc(DAY, 6), "UTC"));
        List<String> versions = rowVersions();
        assertThat(read(0, false, DAY, after, before, later)).isEqualTo(cold);
        assertThat(rowVersions()).isEqualTo(versions);

        // 模拟绕开业务入口的维护操作，显式强刷必须覆盖非空旧列表。
        jdbc.update("UPDATE patient_bga_records SET is_deleted = true WHERE id = ?", last);
        assertIds(read(1, true, later, DAY, before, after).getLast());
        assertIds(read(0, false, later).getFirst());
    }

    @Test
    void restoresLisOriginOnlyForOlderCachedRecords() {
        long imported = record(utc(DAY, 9));
        jdbc.update("UPDATE patient_bga_records SET lis_item_code = 'GAS' WHERE id = ?", imported);
        record(utc(DAY, 10));
        PatientSnapshotPB fresh = read(1, false, DAY).getFirst();
        assertThat(fresh.getBgaRecords(0).getLisItemCode()).isEqualTo("GAS");
        assertThat(fresh.getBgaRecords(1).hasLisItemCode()).isTrue();
        assertThat(fresh.getBgaRecords(1).getLisItemCode()).isEmpty();
        PatientSnapshotPB.Builder cached = fresh.toBuilder();
        cached.getBgaRecordsBuilder(0).clearLisItemCode();
        store(cached.build());
        PatientSnapshotPB restored = read(1, false, DAY).getFirst();
        assertThat(restored.getBgaRecordsList()).isEqualTo(fresh.getBgaRecordsList());
        assertThat(read(0, false, DAY).getFirst()).isEqualTo(restored);
    }

    @Test
    void upgradesLegacyReportTimesAndSignatureIdsOnceAndSkipsEmptyDays() {
        LocalDateTime time = utc(DAY, 9).plusSeconds(36).plusNanos(123_000);
        long id = record(time);
        jdbc.update("UPDATE patient_bga_records SET recorded_by = '17' WHERE id = ?", id);
        List<PatientSnapshotPB> fresh = read(1, false, DAY, DAY.plusDays(1));
        PatientSnapshotPB.Builder legacy = fresh.getFirst().toBuilder();
        legacy.getBgaRecordsBuilder(0).clearEffectiveTimeUtcIso8601()
            .clearRecordedByAccountId().clearReviewedByAccountId();
        store(legacy.build());
        List<PatientSnapshotPB> restored = read(1, false, DAY, DAY.plusDays(1));
        assertThat(restored.getLast()).isEqualTo(fresh.getLast());
        PatientBgaRecordPB row = restored.getFirst().getBgaRecords(0);
        assertThat(row.getEffectiveTimeUtcIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(time, "UTC"));
        assertThat(row.getRecordedByAccountId()).isEqualTo("17");
        assertThat(row.hasReviewedByAccountId()).isTrue();
        assertThat(row.getReviewedByAccountId()).isEmpty();
        assertThat(read(0, false, DAY, DAY.plusDays(1))).isEqualTo(restored);
    }

    @Test
    void fillsOnlyMissingBgaFieldsAndPreservesUnrelatedDaysAndUnknownFields() {
        LocalDate after = DAY.plusDays(1);
        List<PatientSnapshotPB> empty = read(1, false, DAY, after);
        PatientSnapshotPB legacy = empty.getFirst().toBuilder().clearBgaRecordSaIso8601()
            .setUnknownFields(UnknownFieldSet.newBuilder().mergeVarintField(999, 7).build())
            .build();
        store(legacy);
        long id = record(utc(DAY, 9));
        String hotVersion = rowVersions().getLast();
        List<PatientSnapshotPB> filled = read(1, false, DAY, after);
        assertIds(filled.getFirst(), id);
        assertThat(filled.getFirst().toBuilder().clearBgaRecords()
            .clearBgaRecordSaIso8601().build()).isEqualTo(legacy);
        assertThat(filled.getLast()).isEqualTo(empty.getLast());
        assertThat(rowVersions().getLast()).isEqualTo(hotVersion);
        assertThat(read(0, false, DAY, after)).isEqualTo(filled);

        // 即使整行和窗口正常，模块时间损坏也要恢复；无明细主记录依然存在。
        store(filled.getFirst().toBuilder().setBgaRecordSaIso8601("broken").build());
        assertIds(read(1, false, DAY).getFirst(), id);
        assertThat(jdbc.queryForObject("""
            SELECT recorded_at IS NULL AND recorded_by IS NULL FROM patient_bga_records WHERE id = ?
            """, Boolean.class, id)).isTrue();
    }

    @Test
    void refreshWaitingOnPatientLockSeesCommittedDeletionAndNeverRestoresOldValues()
        throws Exception {
        long id = record(utc(DAY, 9));
        assertIds(read(1, false, DAY).getFirst(), id);
        String version = BgaReviewVersion.of(records.findById(id).orElseThrow(), List.of());
        CompletableFuture<List<PatientSnapshotPB>> pending = locks.byId(id, owner -> {
            int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            CompletableFuture<List<PatientSnapshotPB>> request =
                CompletableFuture.supplyAsync(() -> get(false, DAY));
            await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                    WHERE datname = current_database() AND ? = ANY(pg_blocking_pids(pid))
                    AND query LIKE '%app_transaction_locks%')
                """, Boolean.class, holder));
            assertThat(writer.delete(id, owner, version,
                new CurrentAccount("editor", "editor", "修改人"))).isEqualTo(StatusCode.OK);
            return request;
        }, null);
        assertIds(pending.get(10, TimeUnit.SECONDS).getFirst());
        assertIds(get(false, DAY).getFirst());
    }

    private void assertIds(PatientSnapshotPB day, Long... ids) {
        assertThat(day.getBgaRecordsList()).extracting(PatientBgaRecordPB::getId)
            .containsExactly(ids);
    }

    private List<PatientSnapshotPB> read(int expected, boolean force, LocalDate... dates) {
        Logger logger = (Logger) LoggerFactory.getLogger(JdbcTemplate.class);
        Level before = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            List<PatientSnapshotPB> days = get(force, dates);
            assertThat(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(sql -> sql.contains("patient_bga_record")).toList())
                .hasSize(expected).allSatisfy(sql -> assertThat(sql)
                    .contains("patient_bga_records", "patient_bga_record_details",
                        "WITH ORDINALITY"));
            return days;
        } finally {
            logger.setLevel(before);
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private List<PatientSnapshotPB> get(boolean force, LocalDate... dates) {
        Pair<ReturnCode, List<PatientSnapshotPB>> response =
            service.get(pid, List.of(dates), force);
        assertThat(response.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response.getSecond();
    }

    private List<String> rowVersions() {
        return jdbc.queryForList("""
            SELECT xmin::text FROM patient_snapshots WHERE pid = ? ORDER BY statistics_date
            """, String.class, pid);
    }

    private void store(PatientSnapshotPB snapshot) {
        jdbc.update("""
            UPDATE patient_snapshots SET payload = ? WHERE pid = ? AND statistics_date = ?
            """, ProtoUtils.encodePatientSnapshot(snapshot), pid, DAY);
    }

    private long record(LocalDateTime time) {
        return jdbc.queryForObject("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at, is_deleted)
            VALUES (?, ?, 1, ?, ?, false) RETURNING id
            """, Long.class, pid, DEPT, time, time);
    }

    private void shift(LocalDate date, int hour) {
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 6, ?, ?, ?, false)
            """, DEPT, hour, utc(date, 0), utc(date, 0));
    }

    private LocalDateTime utc(LocalDate date, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, 0), config.getZoneId());
    }

    private static final String DEPT = "snapshot-bga-read";
    private static final LocalDate DAY = LocalDate.of(2025, 5, 12);
    @Autowired private Config config;
    @Autowired private SnapshotService service;
    @Autowired private BgaRecordLocks locks;
    @Autowired private BgaRecordWriter writer;
    @Autowired private PatientBgaRecordRepository records;
    @Autowired private JdbcTemplate jdbc;
    private long pid;
}
