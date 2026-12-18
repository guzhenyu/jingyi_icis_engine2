package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdatePatientMonitoringGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdatePatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.PatientRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BalanceSnapshotTests extends TestsBase {
    @BeforeEach
    void admit() {
        departments.save(new RbacDepartment(DEPT, DEPT));
        locks.execute(List.of(LockKeys.deptMonitoringGroup(DEPT)), () -> {
            metadata.initDept(DEPT);
            return null;
        });
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            29382L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT);
        patient.setId(null);
        patient.setAdmissionTime(midnight(DAY.minusDays(1)));
        patient.setDischargeTime(null);
        pid = patients.save(patient).getId();
        // 同一时刻可能分属两个不同的统计日。
        shift(DAY.minusDays(2), 6);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", pid);
        jdbc.update("""
            DELETE FROM patient_monitoring_group_params WHERE patient_monitoring_group_id IN
            (SELECT id FROM patient_monitoring_groups WHERE pid = ?)
            """, pid);
        jdbc.update("DELETE FROM patient_monitoring_groups WHERE pid = ?", pid);
        patients.deleteById(pid);
    }

    @Test
    void actualWritesInvalidateBothModulesAndKeepEmptyDistinctFromZero() {
        LocalDateTime time = utc(DAY, 12, 15);
        LocalDateTime now = time.plusHours(1);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(now);
            PatientSnapshotPB empty = get(DAY);
            assertThat(empty.hasBalance()).isTrue();
            assertThat(empty.getBalanceSaIso8601()).isNotBlank();
            assertThat(empty.getBalanceLmaIso8601()).isEmpty();
            assertThat(empty.getBalance().getRecordList()).isEmpty();
            assertThat(empty.getBalance().getCoveredParamCodesList())
                .contains(INTAKE, OUTPUT).doesNotHaveDuplicates();

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(1));
            long id = add(time);
            PatientSnapshotPB dirty = stored(DAY);
            assertThat(dirty.getBalanceLmaIso8601()).isNotBlank();
            assertThat(dirty.getObservationLmaIso8601()).isNotBlank();
            assertThat(dirty.getBalanceSaIso8601()).isEqualTo(empty.getBalanceSaIso8601());
            assertThat(dirty.getBalance()).isEqualTo(empty.getBalance());

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(2));
            PatientSnapshotPB first = get(DAY);
            assertThat(first.getBalanceLmaIso8601()).isEqualTo(dirty.getBalanceLmaIso8601());
            assertThat(first.getBalance().getRecord(0).getRecordId()).isEqualTo(id);
            assertThat(first.getBalance().getRecordList())
                .isEqualTo(first.getObservation().getRecordList());

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(3));
            assertThat(writer.updateRecord(UpdatePatientMonitoringRecordReq.newBuilder().setId(id)
                .setValue(GenericValuePB.newBuilder().setFloatVal(0)).build(), "admin")
                .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(4));
            PatientSnapshotPB changed = get(DAY);
            assertThat(changed.getBalanceLmaIso8601()).isNotEqualTo(first.getBalanceLmaIso8601());
            MonitoringRecordFactPB zero = changed.getBalance().getRecord(0);
            assertThat(zero.getRecordId()).isNotEqualTo(id);
            assertThat(zero.getRecordedValue().getValue().getFloatVal()).isZero();

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(5));
            assertThat(writer.deleteRecord(zero.getRecordId(), "admin").getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(6));
            PatientSnapshotPB cleared = get(DAY);
            assertThat(cleared.getBalance().getRecordList()).isEmpty();
            assertThat(cleared.getBalance().getCoveredParamCodesList()).contains(INTAKE);
            assertThat(cleared.getBalanceSaIso8601()).isNotEqualTo(changed.getBalanceSaIso8601());
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(7));
            assertThat(get(DAY)).isEqualTo(cleared);
        }
    }

    @Test
    void slowWriterClockCannotHideIntakeChangesFromTheNextPrint() {
        LocalDateTime time = utc(DAY, 12, 15);
        LocalDateTime now = time.plusDays(2);
        StatsDayWindow day = resolver.resolveByDate(DAY, DEPT);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(now);
            PatientSnapshotPB first = get(DAY);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.minusSeconds(3));
            long id = add(time);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(1));
            PatientSnapshotPB printed = reports.readDay(pid, DEPT, day).snapshot();
            assertThat(printed.getObservation().getRecordList())
                .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(id);
            assertThat(printed.getScoreGroupSaIso8601()).isEqualTo(first.getScoreGroupSaIso8601());
            assertThat(get(DAY).getBalance().getRecordList())
                .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(id);

            clock.when(TimeUtils::getNowUtc).thenReturn(now.minusSeconds(2));
            assertThat(writer.deleteRecord(id, "admin").getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(2));
            assertThat(reports.readDay(pid, DEPT, day).snapshot().getObservation().getRecordList())
                .isEmpty();
            assertThat(get(DAY).getBalance().getRecordList()).isEmpty();
        }
    }

    @Test
    void cleanDaysShareGroupDictionaryAndTubeQueriesWithoutReloadingFacts() {
        List<LocalDate> dates = List.of(DAY, DAY.plusDays(1), DAY.plusDays(2));
        assertThat(service.get(pid, dates, false).getSecond()).hasSize(3);
        Logger logger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level original = logger.getLevel();
        ListAppender<ILoggingEvent> statements = new ListAppender<>();
        statements.start();
        logger.addAppender(statements);
        try {
            logger.setLevel(Level.DEBUG);
            assertThat(service.get(pid, dates, false).getSecond()).hasSize(3);
        } finally {
            logger.setLevel(original);
            logger.detachAppender(statements);
            statements.stop();
        }
        List<String> sql = statements.list.stream().map(ILoggingEvent::getFormattedMessage)
            .map(query -> query.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")).toList();
        assertThat(sql).filteredOn(q -> q.contains(" from patient_monitoring_groups ")).hasSize(1);
        assertThat(sql).filteredOn(q -> q.contains(" from patient_tube_records ")).hasSize(1);
        assertThat(sql).filteredOn(q -> q.contains(" from monitoring_params "))
            .singleElement().asString().contains(".code in (");
        assertThat(sql).noneMatch(q -> q.contains(" from patient_monitoring_records "));
    }

    @Test
    void oldSnapshotFillsMissingBalanceAndReusesCoveredEmptyCodes() {
        PatientSnapshotPB initial = get(DAY);
        PatientSnapshot row = snapshots.findByPidAndStatisticsDateIn(pid, List.of(DAY)).getFirst();
        PatientSnapshotPB legacy = initial.toBuilder().clearBalance().clearBalanceSaIso8601()
            .build();
        row.setPayload(ProtoUtils.encodePatientSnapshot(legacy));
        snapshots.save(row);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            LocalDateTime later = TimeUtils.fromIso8601String(initial.getBalanceSaIso8601(), "UTC")
                .plusMinutes(1);
            clock.when(TimeUtils::getNowUtc).thenReturn(later);
            PatientSnapshotPB filled = get(DAY);
            assertThat(filled.hasBalance()).isTrue();
            assertThat(filled.getBalanceSaIso8601()).isNotEmpty();
            assertThat(filled.getBalance().getCoveredParamCodesList()).contains(INTAKE, OUTPUT);
            assertThat(filled.getBalance().getRecordList()).isEmpty();
            assertThat(filled.getObservationSaIso8601())
                .isEqualTo(initial.getObservationSaIso8601());
            clock.when(TimeUtils::getNowUtc).thenReturn(later.plusMinutes(1));
            assertThat(get(DAY).getBalanceSaIso8601()).isEqualTo(filled.getBalanceSaIso8601());
        }
    }

    @Test
    void refreshKeepsSourcePrecisionWithoutWritingLayoutMedicationOrSummaries() {
        LocalDateTime time = utc(DAY, 12, 0);
        LocalDateTime precise = time.plusSeconds(15).plusNanos(123456000);
        List<PatientMonitoringRecord> rows = records.saveAll(List.of(
            row(INTAKE, "dev-1", precise),
            row(OUTPUT, "", time),
            row(INTAKE, "", time),
            row(INTAKE, "medication", time.plusHours(1)),
            row("intravenous_intake", "medication", time),
            row(MonEnums.NET_HOURLY_IN_CODE, "", time),
            row(MonEnums.NET_HOURLY_OUT_CODE, "", time),
            row(OUTPUT, "", time.plusHours(2)).toBuilder().isDeleted(true).build()));

        PatientSnapshotPB snapshot = get(DAY);
        assertThat(snapshot.getBalance().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId)
            .containsExactly(rows.get(1).getId(), rows.get(2).getId(), rows.get(0).getId());
        MonitoringRecordFactPB device = snapshot.getBalance().getRecord(2);
        assertThat(device.getSource()).isEqualTo("dev-1");
        assertThat(device.getRecordedValueText()).isEqualTo("5.500");
        assertThat(device.getUnit()).isEqualTo("ml");
        assertThat(device.getEffectiveTimeIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(precise, "UTC"));
        assertThat(snapshot.getBalance().getCoveredParamCodesList())
            .doesNotContain(MonEnums.NET_HOURLY_IN_CODE, MonEnums.NET_HOURLY_OUT_CODE);
        assertThat(groups.findByPid(pid)).isEmpty();
        assertThat(records.findAllByPidAndEffectiveTimeRange(
            pid, midnight(DAY), midnight(DAY.plusDays(1))))
            .containsExactlyInAnyOrderElementsOf(rows);
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM patient_monitoring_record_stats_daily WHERE pid = ?",
            Long.class, pid)).isZero();
    }

    @Test
    @WithMockUser(username = "admin", roles = "1")
    void changingPatientGroupRereadsWholeDayAndPrunesCoverageWithoutFactChanges() {
        // test_param2_in 在字典里是入量，但没有加入科室默认组。
        String extra = "test_param2_in";
        List<PatientMonitoringRecord> rows = records.saveAll(List.of(
            row(extra, "", utc(DAY, 6, 0)),
            row(INTAKE, "", utc(DAY, 12, 0)),
            row(extra, "", utc(DAY.plusDays(1), 5, 59))));
        PatientSnapshotPB defaults = get(DAY);
        assertThat(defaults.getBalance().getCoveredParamCodesList())
            .contains(INTAKE, OUTPUT).doesNotContain(extra);
        assertThat(defaults.getBalance().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(rows.get(1).getId());
        assertThat(groups.findByPid(pid)).isEmpty();

        setIntakeGroup(INTAKE, extra);
        assertThat(stored(DAY)).isEqualTo(defaults);
        PatientSnapshotPB both = get(DAY);
        assertThat(both.getBalanceLmaIso8601()).isEmpty();
        assertThat(both.getBalance().getCoveredParamCodesList())
            .containsExactlyInAnyOrder(INTAKE, OUTPUT, extra);
        assertThat(both.getBalance().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId)
            .containsExactlyElementsOf(rows.stream().map(PatientMonitoringRecord::getId).toList());

        setIntakeGroup(INTAKE);
        assertThat(stored(DAY)).isEqualTo(both);
        PatientSnapshotPB onlyOriginal = get(DAY);
        assertThat(onlyOriginal.getBalanceLmaIso8601()).isEmpty();
        assertThat(onlyOriginal.getBalance().getCoveredParamCodesList())
            .containsExactlyInAnyOrder(INTAKE, OUTPUT);
        assertThat(onlyOriginal.getBalance().getRecordList())
            .isEqualTo(defaults.getBalance().getRecordList());
        assertThat(records.findByPidAndIsDeletedFalse(pid)).hasSize(3);

        // 两次读快照之间先移出再放回，最终覆盖集合相同。补录仍须使原有快照失效。
        setIntakeGroup(INTAKE, extra);
        get(DAY);
        setIntakeGroup(INTAKE);
        long added = add(extra, utc(DAY, 13, 0));
        assertThat(stored(DAY).getBalanceLmaIso8601()).isNotEmpty();
        setIntakeGroup(INTAKE, extra);
        assertThat(get(DAY).getBalance().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId)
            .containsExactly(rows.get(0).getId(), rows.get(1).getId(), added, rows.get(2).getId());
    }

    @Test
    @WithMockUser(username = "admin", roles = "1")
    void displayCodeOnlyContributesSourceFactsWhenConfiguredInAnIntakeOrOutputGroup() {
        String display = MonEnums.NET_HOURLY_NET_CODE;
        PatientMonitoringRecord manual = records.save(row(display, "", utc(DAY, 12, 0)));
        assertThat(get(DAY).getBalance().getCoveredParamCodesList()).doesNotContain(display);
        setIntakeGroup(INTAKE, display);
        PatientSnapshotPB snapshot = get(DAY);
        assertThat(snapshot.getBalance().getCoveredParamCodesList()).contains(display)
            .doesNotContain(MonEnums.NET_HOURLY_IN_CODE, MonEnums.NET_HOURLY_OUT_CODE);
        assertThat(snapshot.getBalance().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(manual.getId());
    }

    @Test
    void dedicatedMedicationCodeRetainsHistoricalManualValueOnly() {
        String code = "intravenous_intake";
        LocalDateTime time = utc(DAY, 12, 0);
        PatientMonitoringRecord manual = records.save(row(code, "", time));
        PatientMonitoringRecord automatic =
            records.save(row(code, "medication", time.plusHours(1)));

        PatientSnapshotPB snapshot = get(DAY);
        assertThat(snapshot.getBalance().getCoveredParamCodesList()).contains(code);
        assertThat(snapshot.getBalance().getRecordList()).singleElement().satisfies(fact -> {
            assertThat(fact.getRecordId()).isEqualTo(manual.getId());
            assertThat(fact.getParamCode()).isEqualTo(code);
            assertThat(fact.getSource()).isEmpty();
        });
        assertThat(records.findByPidAndIsDeletedFalse(pid))
            .containsExactlyInAnyOrder(manual, automatic);
    }

    @Test
    void balanceAndObservationUseIndependentHalfOpenWindows() {
        LocalDate yesterday = DAY.minusDays(1);
        get(yesterday);
        get(DAY);
        long cutoff = add(utc(DAY, 6, 0));
        assertThat(stored(yesterday).getBalanceLmaIso8601()).isEmpty();
        assertThat(stored(yesterday).getObservationLmaIso8601()).isNotBlank();
        assertThat(stored(DAY).getBalanceLmaIso8601()).isNotBlank();
        assertThat(stored(DAY).getObservationLmaIso8601()).isEmpty();
        PatientSnapshotPB previous = get(yesterday);
        assertThat(previous.getBalance().getRecordList()).isEmpty();
        assertThat(previous.getObservation().getRecord(0).getRecordId()).isEqualTo(cutoff);
        PatientSnapshotPB current = get(DAY);
        assertThat(current.getBalance().getRecord(0).getRecordId()).isEqualTo(cutoff);
        assertThat(current.getObservation().getRecordList()).isEmpty();
    }

    @Test
    void overlapsMarkBothBalanceDaysAndGapsBelongToNeither() {
        LocalDate tomorrow = DAY.plusDays(1);
        LocalDate after = tomorrow.plusDays(1);
        shift(tomorrow, 5);
        shift(after, 7);
        get(DAY);
        get(tomorrow);
        get(after);
        long gap = add(utc(after, 6, 0));
        assertThat(stored(tomorrow).getObservationLmaIso8601()).isNotBlank();
        assertThat(stored(tomorrow).getBalanceLmaIso8601()).isEmpty();
        assertThat(stored(after).getBalanceLmaIso8601()).isEmpty();

        long overlap = add(utc(tomorrow, 5, 30));
        for (LocalDate day : List.of(DAY, tomorrow)) {
            assertThat(stored(day).getBalanceLmaIso8601()).isNotBlank();
            assertThat(get(day).getBalance().getRecordList())
                .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(overlap);
        }
        assertThat(get(tomorrow).getObservation().getRecord(0).getRecordId()).isEqualTo(gap);
        assertThat(get(after).getBalance().getRecordList()).isEmpty();
    }

    @Test
    void malformedInputOnlyInsideBalanceWindowCannotReplaceAnExistingSnapshot() {
        PatientSnapshotPB before = get(DAY);
        // 今日观察从 09:00 开始，06:30 的坏行只有出入量刷新会读到。
        records.save(row(INTAKE, "", utc(DAY, 6, 30)).toBuilder().paramValue("!").build());
        Pair<ReturnCode, List<PatientSnapshotPB>> result = service.get(pid, List.of(DAY), true);
        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(result.getSecond()).isEmpty();
        assertThat(stored(DAY)).isEqualTo(before);
    }

    @Test
    void failedBalanceDayMarkRollsBackSourceAndPreviousDaysObservationMark() {
        LocalDate yesterday = DAY.minusDays(1);
        PatientSnapshotPB before = get(yesterday);
        get(DAY);
        // 06:30 只应修改前一天的观察和今天的出入量，专门拒绝后者。
        jdbc.execute("""
            ALTER TABLE patient_snapshots ADD CONSTRAINT reject_balance_mark
            CHECK (pid <> %d OR statistics_date <> DATE '%s' OR last_modified_at IS NULL)
            """.formatted(pid, DAY));
        try {
            assertThatThrownBy(() -> add(utc(DAY, 6, 30)))
                .isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc.execute("ALTER TABLE patient_snapshots DROP CONSTRAINT reject_balance_mark");
        }
        assertThat(stored(yesterday)).isEqualTo(before);
        assertThat(stored(DAY).getBalanceLmaIso8601()).isEmpty();
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    private void setIntakeGroup(String... codes) {
        int intakeGroup = jdbc.queryForObject("""
            SELECT id FROM dept_monitoring_groups
            WHERE dept_id = ? AND group_type = ? AND balance_role = ? AND is_deleted = FALSE
            """, Integer.class, DEPT, MonEnums.GROUP_TYPE_BALANCE, MonEnums.BALANCE_TYPE_IN);
        UpdatePatientMonitoringGroupReq.Builder request = UpdatePatientMonitoringGroupReq
            .newBuilder().setPid(pid).setMonitoringGroupId(intakeGroup);
        for (String code : codes) {
            request.addParams(MonitoringGroupParamPB.newBuilder().setCode(code)
                .setDisplayOrder(request.getParamsCount() + 1));
        }
        String json = ProtoUtils.protoToJson(request.build());
        assertThat(patientMetadata.updatePatientMonitoringGroup(json).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
    }

    private void shift(LocalDate since, int startHour) {
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, ?, 9, ?, FALSE, ?)
            """, DEPT, startHour, midnight(since), midnight(since));
    }

    private long add(LocalDateTime time) {
        return add(INTAKE, time);
    }

    private long add(String code, LocalDateTime time) {
        AddPatientMonitoringRecordResp response = writer.addRecord(
            AddPatientMonitoringRecordReq.newBuilder().setPid(pid).setDeptId(DEPT)
                .setParamCode(code).setValue(GenericValuePB.newBuilder().setFloatVal(50))
                .setRecordedAtIso8601(TimeUtils.toIso8601String(time, "UTC")).build(), "admin");
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response.getId();
    }

    private PatientMonitoringRecord row(String code, String source, LocalDateTime time) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(5.5f)).build();
        return PatientMonitoringRecord.builder().pid(pid).deptId(DEPT).monitoringParamCode(code)
            .source(source).effectiveTime(time).paramValue(ProtoUtils.encodeMonitoringValue(value))
            .paramValueStr("5.500").unit("ml").modifiedBy("admin").modifiedAt(time).build();
    }

    private LocalDateTime midnight(LocalDate date) {
        return TimeUtils.getDayMidnightUtc(date, ZoneId.of(config.getZoneId()));
    }

    private LocalDateTime utc(LocalDate date, int hour, int minute) {
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, minute), config.getZoneId());
    }

    private PatientSnapshotPB get(LocalDate date) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result = service.get(pid, List.of(date), false);
        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return result.getSecond().getFirst();
    }

    private PatientSnapshotPB stored(LocalDate date) {
        PatientSnapshot row = snapshots.findByPidAndStatisticsDateIn(pid, List.of(date)).getFirst();
        return ProtoUtils.decodePatientSnapshot(row.getPayload());
    }

    private static final String DEPT = "10045";
    private static final String INTAKE = "test_param1_in";
    private static final String OUTPUT = "test_param3_out";
    private static final LocalDate DAY = LocalDate.of(2025, 6, 10);

    @Autowired private Config config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    @Autowired private DeptMonMetaService metadata;
    @Autowired private PatientMonMetaService patientMetadata;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringGroupRepository groups;
    @Autowired private PatientSnapshotRepository snapshots;
    @Autowired private PatientRecordWriter writer;
    @Autowired private SnapshotService service;
    @Autowired private NursingReportReader reports;
    @Autowired private StatsDayWindowResolver resolver;
    private long pid;
}
