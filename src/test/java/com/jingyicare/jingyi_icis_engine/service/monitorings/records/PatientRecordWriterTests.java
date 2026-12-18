package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringTimePointsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdatePatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class PatientRecordWriterTests extends TestsBase {
    private enum Operation { ADD, UPDATE, DELETE }

    @BeforeEach
    void setUpWriter() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        departments.save(new RbacDepartment(DEPT, DEPT));
        time = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2025, 1, 19, 12, 0), config.getZoneId());
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void admissionHourAllowsEditingHourlyOutputAndTemperatureAtAdmission() {
        LocalDateTime hour = time.plusHours(2);
        LocalDateTime admission = hour.plusMinutes(30);
        long pid = seedPatient(23997, admission, null);
        assertThat(addAt(pid, "test_param3_out", hour)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(addAt(pid, "temperature", hour))
            .isEqualTo(StatusCode.EFFECTIVE_TIME_BEFORE_ADMISSION_VALUE);

        AddPatientMonitoringTimePointsReq custom = AddPatientMonitoringTimePointsReq.newBuilder()
            .setPid(pid).setDeptId(DEPT)
            .addTimePointIso8601(TimeUtils.toIso8601String(admission, "UTC")).build();
        assertThat(service.addPatientMonitoringTimePoints(ProtoUtils.protoToJson(custom))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(addAt(pid, "temperature", admission)).isEqualTo(StatusCode.OK_VALUE);
        List<PatientMonitoringRecord> original = records.findByPidAndIsDeletedFalse(pid);
        assertThat(original).hasSize(2);
        for (PatientMonitoringRecord row : original) {
            assertThat(write(Operation.UPDATE, pid, row.getId(), 37))
                .isEqualTo(StatusCode.OK_VALUE);
        }
        assertThat(records.findByPidAndIsDeletedFalse(pid)).hasSize(2).allSatisfy(row -> {
            boolean temperature = row.getMonitoringParamCode().equals("temperature");
            assertThat(row.getEffectiveTime()).isEqualTo(temperature ? admission : hour);
            assertThat(ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue()
                .getFloatVal()).isEqualTo(37f);
        });
    }

    @Test
    void temperatureBeforeCorrectedAdmissionCanOnlyBeDeleted() {
        LocalDateTime hour = time.plusHours(2);
        long pid = seedPatient(23998, hour, null);
        assertThat(addAt(pid, "temperature", hour)).isEqualTo(StatusCode.OK_VALUE);
        PatientMonitoringRecord original = records.findByPidAndIsDeletedFalse(pid).getFirst();
        PatientRecord patient = patients.findById(pid).orElseThrow();
        patient.setAdmissionTime(hour.plusMinutes(30));
        patients.save(patient);

        assertThat(write(Operation.UPDATE, pid, original.getId(), 37))
            .isEqualTo(StatusCode.EFFECTIVE_TIME_BEFORE_ADMISSION_VALUE);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).containsExactly(original);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        assertThat(write(Operation.DELETE, pid, original.getId(), 0))
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @Test
    void correctedAdmissionOnlyGivesExactHourIntakeThe59MinuteAllowance() {
        long pid = seedPatient(23999, time, null);
        assertThat(addAt(pid, "test_param1_in", time)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(addAt(pid, "test_param1_in", time.plusMinutes(1)))
            .isEqualTo(StatusCode.OK_VALUE);
        PatientRecord patient = patients.findById(pid).orElseThrow();
        patient.setAdmissionTime(time.plusMinutes(59));
        patients.save(patient);

        for (PatientMonitoringRecord row : records.findByPidAndIsDeletedFalse(pid)) {
            int expected = row.getEffectiveTime().equals(time)
                ? StatusCode.OK_VALUE : StatusCode.EFFECTIVE_TIME_BEFORE_ADMISSION_VALUE;
            assertThat(write(Operation.UPDATE, pid, row.getId(), 30)).isEqualTo(expected);
        }
        patient.setAdmissionTime(time.plusMinutes(59).plusSeconds(1));
        patients.save(patient);
        PatientMonitoringRecord hourly = records
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, "test_param1_in", time).orElseThrow();
        assertThat(write(Operation.UPDATE, pid, hourly.getId(), 20))
            .isEqualTo(StatusCode.EFFECTIVE_TIME_BEFORE_ADMISSION_VALUE);
    }

    @Test
    void correctingDischargeDoesNotBlockEditingAnExistingRecord() {
        long pid = seedPatient(24000);
        assertThat(addAt(pid, "temperature", time)).isEqualTo(StatusCode.OK_VALUE);
        long id = records.findByPidAndIsDeletedFalse(pid).getFirst().getId();
        PatientRecord patient = patients.findById(pid).orElseThrow();
        patient.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_DISCHARGED);
        patient.setDischargeTime(time.minusMinutes(1));
        patients.save(patient);

        assertThat(write(Operation.UPDATE, pid, id, 37)).isEqualTo(StatusCode.OK_VALUE);
        assertSingleValue(pid, 37);
    }

    @Test
    void hourlyIntakeChecksAdmissionThroughMinute59AndKeepsTheOriginalMinute() {
        long pid = seedPatient(23993, time.plusMinutes(59), null);
        assertThat(addAt(pid, "test_param1_in", time)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(addAt(pid, "test_param1_in", time))
            .isEqualTo(StatusCode.PATIENT_MONITORING_RECORD_ALREADY_EXISTS_VALUE);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).singleElement()
            .satisfies(row -> assertThat(row.getEffectiveTime()).isEqualTo(time));

        long later = seedPatient(23994, time.plusMinutes(59).plusSeconds(1), null);
        assertThat(addAt(later, "test_param1_in", time))
            .isEqualTo(StatusCode.EFFECTIVE_TIME_BEFORE_ADMISSION_VALUE);
    }

    @Test
    void onlyExactHourIntakeAndOutputCanPrecedeAdmissionWithinTheHour() {
        long pid = seedPatient(23995, time.plusMinutes(30), null);
        int beforeAdmission = StatusCode.EFFECTIVE_TIME_BEFORE_ADMISSION_VALUE;
        assertThat(addAt(pid, "test_param1_in", time.minusHours(1))).isEqualTo(beforeAdmission);
        assertThat(addAt(pid, "test_param3_out", time.plusMinutes(1))).isEqualTo(beforeAdmission);
        assertThat(addAt(pid, "test_param1_in", time.plusSeconds(1))).isEqualTo(beforeAdmission);
        assertThat(addAt(pid, "test_param3_out", time.plusNanos(1))).isEqualTo(beforeAdmission);
        // 编码带有 _in，但该参数未配置为入量。
        assertThat(addAt(pid, "test_param5_in", time)).isEqualTo(beforeAdmission);
        assertThat(addAt(pid, "hourly_balance", time)).isEqualTo(beforeAdmission);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @Test
    void hourlyBalanceChecksDischargeAtTheOriginalTime() {
        long pid = seedPatient(23996, time.plusMinutes(30), time.plusMinutes(45));
        assertThat(addAt(pid, "test_param1_in", time)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(addAt(pid, "test_param3_out", time.plusHours(1)))
            .isEqualTo(StatusCode.EFFECTIVE_TIME_AFTER_DISCHARGE_VALUE);
    }

    private int addAt(long pid, String code, LocalDateTime recordedAt) {
        AddPatientMonitoringRecordReq req = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(DEPT).setParamCode(code)
            .setValue(GenericValuePB.newBuilder().setFloatVal(40))
            .setRecordedAtIso8601(TimeUtils.toIso8601StringWithNanos(recordedAt, "UTC")).build();
        return service.addPatientMonitoringRecord(ProtoUtils.protoToJson(req)).getRt().getCode();
    }

    @Test
    void manualValuesUseTheMinuteForWritingAndCheckingDuplicates() {
        long pid = seedPatient(664);
        AddPatientMonitoringRecordReq req = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(DEPT).setParamCode("test_param1_in")
            .setValue(GenericValuePB.newBuilder().setFloatVal(70))
            .setRecordedAtIso8601(TimeUtils.toIso8601StringWithNanos(
                time.plusSeconds(59).plusNanos(999_999_000), "UTC")).build();

        assertThat(service.addPatientMonitoringRecord(ProtoUtils.protoToJson(req))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(write(Operation.ADD, pid, 0, 90))
            .isEqualTo(StatusCode.PATIENT_MONITORING_RECORD_ALREADY_EXISTS_VALUE);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).singleElement()
            .satisfies(row -> assertThat(row.getEffectiveTime()).isEqualTo(time));
        assertSingleValue(pid, 70);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = 87)
    void manualCorrectionKeepsDeviceMetadataOnlyInHistory(Integer deviceId) {
        long pid = seedPatient(deviceId == null ? 23991 : 23992);
        long id = seedOriginalIfNeeded(pid, Operation.UPDATE);
        String note = "device_data.recorded_at=" + time.minusMinutes(1);
        PatientMonitoringRecord original = records.save(records.findById(id).orElseThrow()
            .toBuilder().source("dev-1").deviceId(deviceId).note(note).build());

        // 原值重提仍是原设备记录，包括仅按科室和床号采集的无设备 ID 样本。
        assertThat(write(Operation.UPDATE, pid, id, 10)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).containsExactly(original);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();

        assertThat(write(Operation.UPDATE, pid, id, 30)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).singleElement().satisfies(row -> {
            assertThat(row.getId()).isNotEqualTo(id);
            assertThat(row.getEffectiveTime()).isEqualTo(time);
            assertThat(row.getSource()).isEmpty();
            assertThat(row.getDeviceId()).isNull();
            assertThat(row.getNote()).isEmpty();
            assertThat(ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue()
                .getFloatVal()).isEqualTo(30f);
        });
        assertThat(records.findByPidAndIsDeletedTrue(pid)).singleElement().satisfies(row -> {
            assertThat(row.getId()).isEqualTo(id);
            assertThat(row.getSource()).isEqualTo("dev-1");
            assertThat(row.getDeviceId()).isEqualTo(deviceId);
            assertThat(row.getNote()).isEqualTo(note);
            assertThat(row.getParamValue()).isEqualTo(original.getParamValue());
            assertThat(row.getDeleteReason()).isEqualTo("updated");
        });
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void failedInvalidationRollsBackManualRecordAndHistoryThenAllowsRetry(Operation operation) {
        long pid = seedPatient(651L + operation.ordinal());
        long id = seedOriginalIfNeeded(pid, operation);
        PatientNursingReport report = seedReport(pid);
        List<PatientMonitoringRecord> before = records.findByPidAndIsDeletedFalse(pid);

        // 在 PostgreSQL 实际写回护理单时触发错误，覆盖刷新和提交阶段的失败。
        jdbc.execute("""
            ALTER TABLE patient_nursing_reports ADD CONSTRAINT reject_manual_invalidation
            CHECK (id <> %d OR latest_data_time = last_processed_at)
            """.formatted(report.getId()));
        try {
            assertThat(write(operation, pid, id, 30))
                .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        } finally {
            jdbc.execute("""
                ALTER TABLE patient_nursing_reports DROP CONSTRAINT reject_manual_invalidation
                """);
        }
        assertThat(records.findByPidAndIsDeletedFalse(pid)).containsExactlyElementsOf(before);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        assertThat(reports.findByPid(pid)).containsExactly(report);

        assertThat(write(operation, pid, id, 30)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(reports.findById(report.getId()).orElseThrow().getLatestDataTime())
            .isAfter(report.getLatestDataTime());
        assertThat(write(operation, pid, id, 30)).isEqualTo(repeatedStatus(operation));
        if (operation == Operation.DELETE) {
            assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
        } else {
            assertSingleValue(pid, 30);
        }
        if (operation == Operation.ADD) {
            assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        } else {
            assertThat(records.findByPidAndIsDeletedTrue(pid)).singleElement().satisfies(row -> {
                assertThat(row.getId()).isEqualTo(id);
                assertThat(row.getDeletedBy()).isNotBlank();
                assertThat(row.getDeletedAt()).isNotNull();
                assertThat(row.getDeleteReason())
                    .isEqualTo(operation == Operation.UPDATE ? "updated" : "deleted");
            });
        }
    }

    @Test
    void failedReplacementInsertRestoresOriginalAndReturnsAnError() {
        long pid = seedPatient(663);
        long id = seedOriginalIfNeeded(pid, Operation.UPDATE);
        PatientNursingReport report = seedReport(pid);
        // 允许原行软删，拒绝随后插入的新版本。
        jdbc.execute("""
            ALTER TABLE patient_monitoring_records ADD CONSTRAINT reject_new_monitoring_version
            CHECK (pid <> %d OR id = %d)
            """.formatted(pid, id));
        try {
            assertThat(write(Operation.UPDATE, pid, id, 20))
                .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        } finally {
            jdbc.execute("""
                ALTER TABLE patient_monitoring_records DROP CONSTRAINT reject_new_monitoring_version
                """);
        }
        assertSingleValue(pid, 10);
        assertThat(records.findByIdAndIsDeletedFalse(id)).isPresent();
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        assertThat(reports.findByPid(pid)).containsExactly(report);
        assertThat(write(Operation.UPDATE, pid, id, 20)).isEqualTo(StatusCode.OK_VALUE);
        assertSingleValue(pid, 20);
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void waitingRequestRechecksCommittedStateAndOtherPatientCanWrite(Operation next)
        throws Exception {
        long pid = seedPatient(654L + next.ordinal());
        long otherPid = seedPatient(657L + next.ordinal());
        long id = seedOriginalIfNeeded(pid, next);
        PatientNursingReport report = seedReport(pid);
        Operation first = next == Operation.ADD ? Operation.ADD : Operation.UPDATE;
        try (ExecutorService pool = new DelegatingSecurityContextExecutorService(
            Executors.newFixedThreadPool(3))) {
            List<Future<Integer>> requests = transactions.execute(status -> {
                // 仅锁护理单行，将首个真实写请求停在提交前，观察后续请求实际等待的 SQL。
                int holder = jdbc.queryForObject("""
                    SELECT pg_backend_pid() FROM patient_nursing_reports WHERE id = ? FOR UPDATE
                    """, Integer.class, report.getId());
                Future<Integer> writing = pool.submit(() -> write(first, pid, id, 30));
                int writer = awaitBlocked(holder, "patient_nursing_reports");
                Future<Integer> waiting = pool.submit(() -> write(next, pid, id, 40));
                awaitBlocked(writer, "app_transaction_locks");
                Future<Integer> other = pool.submit(() -> write(Operation.ADD, otherPid, 0, 50));
                await().atMost(10, TimeUnit.SECONDS).until(other::isDone);
                if (id == 0) {
                    assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
                } else {
                    assertSingleValue(pid, 10);
                }
                assertSingleValue(otherPid, 50);
                return List.of(writing, waiting, other);
            });
            assertThat(requests.getFirst().get(10, TimeUnit.SECONDS))
                .isEqualTo(StatusCode.OK_VALUE);
            assertThat(requests.get(1).get(10, TimeUnit.SECONDS)).isEqualTo(repeatedStatus(next));
            assertThat(requests.getLast().get(10, TimeUnit.SECONDS)).isEqualTo(StatusCode.OK_VALUE);
        }

        // 修改会生成新 ID。排队中的旧 ID 更新或删除都不能影响新行。
        assertSingleValue(pid, 30);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).hasSize(id == 0 ? 0 : 1);
    }

    private int awaitBlocked(int holder, String table) {
        return await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
            SELECT coalesce(min(pid), 0) FROM pg_stat_activity
            WHERE datname = current_database() AND ? = ANY(pg_blocking_pids(pid))
              AND query ILIKE ?
            """, Integer.class, holder, "%" + table + "%"), pid -> pid > 0);
    }

    private long seedPatient(long key) {
        return seedPatient(key, time.minusDays(1), null);
    }

    private long seedPatient(long key, LocalDateTime admission, LocalDateTime discharge) {
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            key, discharge == null ? PatientEnums.ADMISSION_STATUS_ADMITTED
                : PatientEnums.ADMISSION_STATUS_DISCHARGED, DEPT);
        patient.setId(null);
        patient.setAdmissionTime(admission);
        patient.setDischargeTime(discharge);
        return patients.save(patient).getId();
    }

    private long seedOriginalIfNeeded(long pid, Operation operation) {
        if (operation == Operation.ADD) return 0;
        assertThat(write(Operation.ADD, pid, 0, 10)).isEqualTo(StatusCode.OK_VALUE);
        return records.findByPidAndIsDeletedFalse(pid).getFirst().getId();
    }

    private PatientNursingReport seedReport(long pid) {
        return reports.save(PatientNursingReport.builder().pid(pid)
            .effectiveTimeMidnight(TimeUtils.getLocalMidnightUtc(time, config.getZoneId()))
            .lastProcessedAt(time).latestDataTime(time).build());
    }

    private int write(Operation operation, long pid, long id, float value) {
        GenericValuePB amount = GenericValuePB.newBuilder().setFloatVal(value).build();
        return switch (operation) {
            case ADD -> service.addPatientMonitoringRecord(ProtoUtils.protoToJson(
                AddPatientMonitoringRecordReq.newBuilder().setPid(pid).setDeptId(DEPT)
                    .setRecordedAtIso8601(TimeUtils.toIso8601String(time, config.getZoneId()))
                    .setParamCode("test_param1_in").setValue(amount).build())).getRt().getCode();
            case UPDATE -> service.updatePatientMonitoringRecord(ProtoUtils.protoToJson(
                UpdatePatientMonitoringRecordReq.newBuilder().setId(id).setValue(amount)
                    .build())).getRt().getCode();
            case DELETE -> service.deletePatientMonitoringRecord(ProtoUtils.protoToJson(
                DeletePatientMonitoringRecordReq.newBuilder().setId(id).build())).getRt().getCode();
        };
    }

    private int repeatedStatus(Operation operation) {
        return switch (operation) {
            case ADD -> StatusCode.PATIENT_MONITORING_RECORD_ALREADY_EXISTS_VALUE;
            case UPDATE -> StatusCode.PATIENT_MONITORING_RECORD_NOT_EXIST_VALUE;
            case DELETE -> StatusCode.OK_VALUE;
        };
    }

    private void assertSingleValue(long pid, float expected) {
        assertThat(records.findByPidAndIsDeletedFalse(pid)).singleElement().satisfies(row ->
            assertThat(ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue()
                .getFloatVal()).isEqualTo(expected));
    }

    private static final String DEPT = "monitoring-manual-writer";

    @Autowired private Config config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private PatientMonitoringService service;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientNursingReportRepository reports;
    private LocalDateTime time;
}
