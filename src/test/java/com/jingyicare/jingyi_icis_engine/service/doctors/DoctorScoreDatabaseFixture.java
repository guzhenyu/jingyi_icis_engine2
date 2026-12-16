package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.google.protobuf.Message;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DeptDoctorScoreTypeRepository;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DoctorScoreRepository;
import com.jingyicare.jingyi_icis_engine.service.doctors.meta.DoctorScoreTypeService;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 各用例使用独立的患者和科室。统计日查询的 SQL 计数只记录在当前测试中。 */
abstract class DoctorScoreDatabaseFixture extends TestsBase {
    @BeforeEach
    void prepare() {
        login();
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time) VALUES (?, ?) RETURNING id
            """, Long.class, DEPT, start(-3));
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 6, 8, ?, ?, false)
            """, DEPT, start(-3), start(-3));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        for (String table : List.of("doctor_scores", "patient_snapshots",
            "patient_target_daily_balances")) {
            jdbc.update("DELETE FROM " + table + " WHERE pid = ?", pid);
        }
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM dept_doctor_score_types WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?, ?)",
            LockKeys.patientDoctorScore(pid), LockKeys.patientSnapshot(pid),
            LockKeys.medicationOrderGroup(pid), LockKeys.deptDoctorScoreType(DEPT),
            LockKeys.patientTargetDailyBalance(pid));
    }

    List<PatientSnapshotPB> days(int queries, boolean force, LocalDate... dates) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result = readWithScoreSql(
            () -> snapshots.get(pid, List.of(dates), force),
            statements -> assertThat(statements).hasSize(queries));
        assertThat(result.getFirst().getCode()).isZero();
        return result.getSecond();
    }

    <T> T readWithScoreSql(Supplier<T> query, Consumer<List<String>> verify) {
        Logger logger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level old = logger.getLevel();
        ListAppender<ILoggingEvent> sql = new ListAppender<>();
        sql.start();
        logger.addAppender(sql);
        logger.setLevel(Level.DEBUG);
        try {
            T result = query.get();
            verify.accept(sql.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(statement -> statement.contains(" from doctor_scores ")).toList());
            return result;
        } finally {
            logger.setLevel(old);
            logger.detachAppender(sql);
            sql.stop();
        }
    }

    List<String> missing(String type, Message score) {
        return calculator.calculate(type, score).assessment().getMissingCodeList();
    }

    List<String> sofaMissing() {
        return missing("Sofa", SOFAScorePB.getDefaultInstance());
    }

    String sofaVersion(Long id) {
        return reader.list("Sofa", pid, null, null, 0).getSofaList().stream()
            .filter(row -> row.getId() == id).findFirst().orElseThrow().getVersion();
    }

    ReturnCode move(Long id, LocalDateTime time, String version) {
        return writer.save("Sofa", null, id, iso(time), "", "",
            SOFAScorePB.getDefaultInstance(), sofaMissing(), version).getFirst();
    }

    Pair<ReturnCode, Long> saveSofa(Long id, LocalDateTime time) {
        return writer.save("Sofa", id == null ? pid : null, id, iso(time), "", "",
            SOFAScorePB.getDefaultInstance(), sofaMissing(), id == null ? "" : sofaVersion(id));
    }

    static void login() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
    }

    int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE pid = ?",
            Integer.class, pid);
    }

    LocalDateTime start(int days) {
        return TimeUtils.getUtcFromLocalDateTime(DAY.plusDays(days).atTime(8, 0),
            config.getZoneId());
    }

    static String iso(LocalDateTime utc) {
        return TimeUtils.toIso8601String(utc, "UTC");
    }

    static final LocalDate DAY = LocalDate.of(2025, 3, 12);
    static final String DEPT = "snapshot-doctors";
    @Autowired DoctorScoreCalculator calculator;
    @Autowired JdbcTemplate jdbc;
    @Autowired Config config;
    @Autowired DoctorScoreReader reader;
    @Autowired DoctorScoreWriter writer;
    @Autowired DoctorScoreRepository scores;
    @Autowired DeptDoctorScoreTypeRepository typeRepo;
    @Autowired DoctorScoreTypeService menus;
    @Autowired SnapshotService snapshots;
    long pid;
}
