package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.*;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.device.DeviceEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class DeviceRecordCollectorTests extends TestsBase {
    @Test
    void collectedCutoffSampleMarksOnlyItsSnapshotAndBothAffectedReportsOnce() {
        admit(2217L);
        LocalDate day = LocalDate.of(2025, 8, 8);
        List<LocalDate> dates = List.of(day.minusDays(1), day);
        StatsDayWindow window = windows.resolveByDate(day, DEPT);
        LocalDateTime cutoff = window.monitoringStartUtc();
        assertThat(cutoff).isEqualTo(window.balanceStartUtc());
        for (LocalDate date : dates) {
            reports.save(PatientNursingReport.builder().pid(pid)
                .effectiveTimeMidnight(windows.resolveByDate(date, DEPT).dayMidnightUtc())
                .latestDataTime(START).lastProcessedAt(START).build());
        }
        samples.save(sample(HR, cutoff, "72"));
        // 刷新快照不能主动采集设备，即使采样表已有数据。
        assertThat(snapshotService.get(pid, dates, false).getSecond()).hasSize(2)
            .allSatisfy(pb -> assertThat(pb.getObservation().getRecordCount()).isZero());
        assertThat(active()).isEmpty();
        RecordTimeRange range = new RecordTimeRange(cutoff, cutoff.plusHours(1));
        collect(SETTINGS, range, List.of(), HR);

        List<PatientNursingReport> changed = reports.findByPid(pid);
        assertThat(changed).hasSize(2).allSatisfy(report ->
            assertThat(report.getLatestDataTime()).isAfter(START));
        List<PatientSnapshotPB> refreshed = snapshotService.get(pid, dates, false).getSecond();
        assertThat(refreshed).hasSize(2);
        assertThat(refreshed.getFirst().getObservationLmaIso8601()).isEmpty();
        assertThat(refreshed.getFirst().getObservation().getRecordCount()).isZero();
        assertThat(refreshed.getLast().getObservationLmaIso8601()).isNotBlank();
        assertThat(refreshed.getLast().getObservation().getRecordList()).singleElement()
            .satisfies(fact -> {
                assertThat(fact.getSource()).isEqualTo("dev-" + DeviceEnums.DEVICE_TYPE_MONITOR);
                assertThat(fact.getRecordedValueText()).isEqualTo("72");
                assertThat(fact.getRecordId()).isEqualTo(active().getFirst().getId());
            });

        List<PatientSnapshot> before = snapshots.findByPidAndStatisticsDateIn(pid, dates);
        collect(SETTINGS, range, List.of(), HR);
        assertThat(snapshots.findByPidAndStatisticsDateIn(pid, dates))
            .containsExactlyInAnyOrderElementsOf(before);
        assertThat(reports.findByPid(pid)).containsExactlyInAnyOrderElementsOf(changed);
    }

    @Test
    void onlyRawSamplesContributeAndAnHourOnTheCustomListIsWrittenOnce() {
        admit(2201L);
        LocalDateTime custom = START.plusMinutes(15);
        LocalDateTime pressure = START.plusMinutes(14);
        // 派生表的两条整点值都比原始样本近，不能参与取值。
        hourly.save(DeviceDataHourly.builder().departmentId(DEPT).deviceBedNumber(bed)
            .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).paramCode(HR)
            .recordedAt(START).recordedStr("derived").build());
        approximate.save(DeviceDataHourlyApprox.builder().departmentId(DEPT).deviceBedNumber(bed)
            .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).paramCode(NIBP)
            .recordedAt(START).recordedStr("derived").build());
        samples.saveAll(List.of(
            sample(HR, START.minusMinutes(2), "75"),
            sample(HR, START.plusMinutes(1), "80"),
            sample(HR, custom.minusSeconds(1), "85"),
            sample("spo2", custom, "97"),
            sample(NIBP, pressure, "123")));

        // 测试库的同名索引默认不唯一，按生产约束单独保护本患者。
        jdbc.execute("""
            CREATE UNIQUE INDEX device_test_active_key ON patient_monitoring_records
            (pid, monitoring_param_code, effective_time)
            WHERE is_deleted = FALSE AND pid = %d
            """.formatted(pid));
        try {
            collect(SETTINGS, ONE_HOUR, List.of(START, custom), HR, NIBP, "spo2");
        } finally {
            jdbc.execute("DROP INDEX device_test_active_key");
        }

        assertThat(active()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime, PatientMonitoringRecord::getParamValueStr,
            PatientMonitoringRecord::getNote).containsExactlyInAnyOrder(
                tuple(HR, START, "80", "device_data.recorded_at=" + START.plusMinutes(1)),
                tuple(NIBP, START, "123", "device_data.recorded_at=" + pressure),
                tuple(NIBP, custom, "123", "device_data.recorded_at=" + pressure),
                tuple("spo2", custom, "97", null));
    }

    @Test
    void bothSampleAndTargetMustBelongToThePatientsBedAtThatTime() {
        admit(2202L);
        LocalDateTime transfer = START.plusHours(1);
        LocalDateTime before = transfer.minusMinutes(15);
        LocalDateTime after = transfer.plusMinutes(15);
        String previousBed = "previous-2202";
        changes.save(PatientBedHistory.builder().patientId(pid).deviceBedNumber(previousBed)
            .hisBedNumber(previousBed).displayBedNumber(previousBed)
            .switchTime(transfer).switchType(PatientEnums.SWITCH_TYPE_NORMAL)
            .modifiedAt(transfer.plusMinutes(1)).build());
        samples.saveAll(List.of(
            sample(HR, before, "70").toBuilder().deviceBedNumber(previousBed).build(),
            sample(HR, transfer.minusMinutes(1), "71").toBuilder()
                .deviceBedNumber(previousBed).build(),
            sample(HR, transfer.plusMinutes(7), "72"),
            sample(HR, after, "73").toBuilder().deviceBedNumber(previousBed).build(),
            sample(HR, after, "74").toBuilder().departmentId("other").build()));

        collect(SETTINGS, new RecordTimeRange(START, START.plusHours(2)),
            List.of(before, after), HR);

        assertThat(active()).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getParamValueStr).containsExactlyInAnyOrder(
                tuple(before, "70"), tuple(transfer, "72"));
    }

    @Test
    void directDeviceBindingUsesActualSecondAndExcludesTheUnbindingTime() {
        admit(2203L);
        LocalDateTime bound = START.plusSeconds(30);
        LocalDateTime unbound = START.plusHours(1).plusSeconds(45);
        int id = devices.save(DeviceInfo.builder().departmentId(DEPT)
            .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).deviceName("monitor-2203")
            .deviceSn("monitor-2203").isDeleted(false).build()).getId();
        bindings.save(PatientDevice.builder().patientId(pid).deviceId(id).bindingTime(bound)
            .unbindingTime(unbound).isDeleted(false).build());
        samples.saveAll(List.of(
            sample(HR, bound, "70").toBuilder().deviceId(id).deviceBedNumber(null).build(),
            sample(HR, bound.plusMinutes(14), "71").toBuilder()
                .deviceId(id).deviceBedNumber(null).build(),
            sample(HR, unbound, "72").toBuilder().deviceId(id).deviceBedNumber(null).build()));

        collect(SETTINGS, new RecordTimeRange(START, START.plusHours(2)),
            List.of(bound, START.plusMinutes(14), unbound), HR);

        assertThat(active()).singleElement().satisfies(record -> {
            assertThat(record.getDeviceId()).isEqualTo(id);
            assertThat(record.getSource()).isEqualTo("dev-" + DeviceEnums.DEVICE_TYPE_MONITOR);
            assertThat(record.getEffectiveTime()).isEqualTo(START.plusMinutes(14));
            assertThat(record.getParamValueStr()).isEqualTo("71");
            assertThat(record.getModifiedBy()).isEqualTo("admin");
        });
    }

    @Test
    void skipsManualDeletedAndPreviouslyCollectedKeysEvenAfterLateExactSample() {
        admit(2204L);
        LocalDateTime deletedTime = START.plusHours(1);
        LocalDateTime missing = START.plusHours(2);
        PatientMonitoringRecord manual = records.save(PatientMonitoringRecord.builder().pid(pid)
            .deptId(DEPT).monitoringParamCode(HR).effectiveTime(START)
            .paramValue("manual").paramValueStr("70").source("").modifiedAt(START).build());
        PatientMonitoringRecord deleted = records.save(manual.toBuilder().id(null)
            .effectiveTime(deletedTime).isDeleted(true).source("dev-1").build());
        samples.saveAll(List.of(sample(HR, START, "91"), sample(HR, deletedTime, "92"),
            sample(HR, missing.minusMinutes(2), "93")));
        // 请求结束时刻在软删整点之后不足一微秒，查重仍须覆盖该整点。
        collect(SETTINGS, new RecordTimeRange(START, deletedTime.plusNanos(400)), List.of(), HR);
        assertThat(active()).containsExactly(manual);

        RecordTimeRange range = new RecordTimeRange(START, START.plusHours(3));
        collect(SETTINGS, range, List.of(), HR);
        List<PatientMonitoringRecord> first = active();
        assertThat(first).contains(manual).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getParamValueStr).containsExactlyInAnyOrder(
                tuple(START, "70"), tuple(missing, "93"));
        samples.save(sample(HR, missing, "94"));
        collect(SETTINGS, range, List.of(), HR);

        assertThat(active()).containsExactlyInAnyOrderElementsOf(first);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).containsExactly(deleted);
    }

    @Test
    void configuredHourlyWindowIncludesBothEndsAndPrefersEarlierOnATie() {
        admit(2205L);
        samples.saveAll(List.of(sample(HR, START.minusMinutes(12), "left"),
            sample(HR, START.plusMinutes(12), "right"),
            sample("spo2", START.plusMinutes(12), "97")));

        collect(SETTINGS, ONE_HOUR, List.of(), HR, "spo2");
        assertThat(active()).isEmpty();
        collect(SETTINGS.toBuilder().setHourlyApproxSeconds(720).build(),
            ONE_HOUR, List.of(), HR, "spo2");

        assertThat(active()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getParamValueStr).containsExactlyInAnyOrder(
                tuple(HR, "left"), tuple("spo2", "97"));
    }

    @Test
    void samplingCanLookAcrossBatchBoundariesInBothDirections() {
        admit(2206L);
        LocalDateTime boundary = START.plusHours(6);
        LocalDateTime custom = boundary.minusMinutes(1);
        samples.saveAll(List.of(sample(HR, boundary.minusMinutes(2), "77"),
            sample(NIBP, boundary.plusSeconds(10), "124")));

        collect(SETTINGS, new RecordTimeRange(START, START.plusHours(7)),
            List.of(custom), HR, NIBP);

        assertThat(active()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime, PatientMonitoringRecord::getParamValueStr)
            .containsExactlyInAnyOrder(tuple(HR, boundary, "77"),
                tuple(NIBP, custom, "124"), tuple(NIBP, boundary, "124"));
    }

    @Test
    void replacementRequiresDirectSampleAtSameTimeAndInvalidValuesAreSkipped() {
        admit(2207L);
        String code = "respiratory_rate";
        String replacement = "vent_respiratory_rate";
        LocalDateTime next = START.plusHours(1);
        samples.saveAll(List.of(
            sample(replacement, START, "16"),
            sample(code, START.plusMinutes(1), "18"),
            sample(replacement, START.plusMinutes(1), "17"),
            sample(replacement, next, "21"),
            sample("temperature", START, "-----"),
            sample("temperature", START.plusMinutes(1), "36.9"),
            sample("temperature", next, "37.16")));

        collect(SETTINGS, new RecordTimeRange(START, START.plusHours(2)),
            List.of(), code, "temperature");

        List<PatientMonitoringRecord> result = active();
        assertThat(result).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime, PatientMonitoringRecord::getParamValueStr)
            .containsExactlyInAnyOrder(
                tuple(code, START, "17"), tuple("temperature", next, "37.2"));
        PatientMonitoringRecord temperature = result.stream()
            .filter(row -> "temperature".equals(row.getMonitoringParamCode()))
            .findFirst().orElseThrow();
        assertThat(ProtoUtils.decodeMonitoringValue(temperature.getParamValue())
            .getValue().getFloatVal()).isEqualTo(37.2f);
    }

    @Test
    void graceAllowsExactSamplesButDoesNotExtendOrdinaryApproximation() {
        admit(2208L);
        LocalDateTime next = START.plusHours(1);
        LocalDateTime end = START.plusHours(2);
        DeptMonitoringSettingsPB settings = SETTINGS.toBuilder()
            .setHeadCustomTimePointGraceMinutes(5).setTailCustomTimePointGraceMinutes(5).build();
        RecordTimeRange request = new RecordTimeRange(START.plusMinutes(5), end.minusMinutes(5));
        // 08:30 位于 08:00 的近似窗口右端点，只能用于 09:00 的左端点。
        samples.saveAll(List.of(sample(NIBP, START.plusMinutes(30), "125"),
            sample(HR, START.plusMinutes(1), "71"), sample(HR, next.plusMinutes(2), "72"),
            sample("spo2", START, "97"), sample("spo2", end, "98")));

        collect(settings, request, List.of(), HR, NIBP, "spo2");

        assertThat(active()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime, PatientMonitoringRecord::getParamValueStr)
            .containsExactlyInAnyOrder(tuple("spo2", START, "97"),
                tuple(NIBP, next, "125"), tuple(HR, next, "72"));
    }

    @Test
    void customMinutePrefersExactThenEarliestAndNewestIdAtTheSameInstant() {
        admit(2209L);
        LocalDateTime minute = START.plusMinutes(15);
        LocalDateTime custom = minute.plusSeconds(30).plusNanos(123_000);
        int id = devices.save(DeviceInfo.builder().departmentId(DEPT)
            .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).deviceName("monitor-2209")
            .deviceSn("monitor-2209").isDeleted(false).build()).getId();
        bindings.save(PatientDevice.builder().patientId(pid).deviceId(id).bindingTime(START)
            .isDeleted(false).build());
        samples.saveAll(List.of(
            sample(HR, minute.minusNanos(1000), "69"),
            sample(HR, custom, "70"),
            sample(HR, custom, "71").toBuilder().deviceId(id).build(),
            sample(HR, custom.plusNanos(1000), "72"),
            sample("spo2", minute, "97"),
            sample("spo2", minute.plusNanos(1000), "98"),
            sample("temp", minute.plusMinutes(1), "36")));

        List<LocalDateTime> times = List.of(minute, custom, custom.plusSeconds(1));
        collect(SETTINGS, ONE_HOUR, times, HR, "spo2", "temp");
        collect(SETTINGS, ONE_HOUR, times, HR, "spo2", "temp");

        assertThat(active()).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getDeviceId, PatientMonitoringRecord::getParamValueStr)
            .containsExactlyInAnyOrder(tuple(minute, id, "71"), tuple(minute, null, "97"));
    }

    @Test
    void widerBatchDoesNotExtendTheWindowOfOtherParametersOrCustomMinutes() {
        admit(2216L);
        LocalDateTime custom = START.plusMinutes(15);
        samples.saveAll(List.of(
            sample(HR, custom.minusSeconds(1), "71"),
            sample(HR, custom.plusMinutes(1), "72"),
            sample("vent_respiratory_rate", custom, "18"),
            sample(NIBP, custom.minusSeconds(1), "124")));

        // 血压窗口覆盖了全部样本，心率仍须命中该分钟，单独存在的替代码不能补值。
        collect(SETTINGS, new RecordTimeRange(custom, custom.plusMinutes(1)),
            List.of(custom), HR, NIBP, "respiratory_rate");

        assertThat(active()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime, PatientMonitoringRecord::getParamValueStr)
            .containsExactly(tuple(NIBP, custom, "124"));
    }

    @Test
    void nonFiniteDeviceNumbersDoNotBecomeZeroOrExtremeReadings() {
        admit(2215L);
        LocalDateTime minute = START.plusMinutes(15);
        samples.saveAll(List.of(
            sample("temperature", minute, "NaN"),
            sample("temperature", minute.plusMinutes(1), "-Infinity"),
            sample("temperature", minute.plusMinutes(2), "1e999"),
            sample("temperature", minute.plusMinutes(3), "0")));

        collect(SETTINGS, ONE_HOUR, List.of(minute, minute.plusMinutes(1),
            minute.plusMinutes(2), minute.plusMinutes(3)), "temperature");

        assertThat(active()).extracting(PatientMonitoringRecord::getEffectiveTime)
            .containsExactly(minute.plusMinutes(3));
    }

    @Test
    void blockedMinuteIncludesLegacyManualAndDeletedRowsWithSeconds() {
        admit(2214L);
        LocalDateTime minute = START.plusMinutes(15);
        PatientMonitoringRecord manual = records.save(PatientMonitoringRecord.builder().pid(pid)
            .deptId(DEPT).monitoringParamCode(HR).effectiveTime(minute.plusSeconds(30))
            .paramValue("manual").paramValueStr("70").source("").modifiedAt(START).build());
        PatientMonitoringRecord deleted = records.save(manual.toBuilder().id(null)
            .monitoringParamCode("spo2").isDeleted(true).build());
        samples.saveAll(List.of(sample(HR, minute, "80"), sample("spo2", minute, "99")));

        collect(SETTINGS, ONE_HOUR, List.of(minute), HR, "spo2");

        assertThat(active()).containsExactly(manual);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).containsExactly(deleted);
    }

    @Test
    void validBindingOverridesBedAndFixedDeviceUntilUnbindingButDeletedBindingDoesNot() {
        long boundPatient = admit(2210L);
        admit(2211L);
        // 设备固定在甲床，且上报仍带甲床号，实际暂时绑定给乙患者。
        int deviceId = devices.save(DeviceInfo.builder().departmentId(DEPT).deviceBedNumber(bed)
            .modifiedAt(START)
            .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).deviceName("monitor-2211")
            .deviceSn("monitor-2211").isDeleted(false).build()).getId();
        LocalDateTime start = START.plusMinutes(15);
        LocalDateTime end = START.plusMinutes(30);
        LocalDateTime deleted = START.plusMinutes(45);
        bindings.saveAll(List.of(
            PatientDevice.builder().patientId(boundPatient).deviceId(deviceId)
                .bindingTime(start).unbindingTime(end).isDeleted(false).build(),
            PatientDevice.builder().patientId(boundPatient).deviceId(deviceId)
                .bindingTime(deleted).isDeleted(true).build()));
        samples.saveAll(List.of(
            sample(HR, start, "71").toBuilder().deviceId(deviceId).build(),
            sample("spo2", start, "98").toBuilder()
                .deviceId(deviceId).deviceBedNumber(null).build(),
            sample(HR, end, "72").toBuilder().deviceId(deviceId).build(),
            sample(HR, deleted, "73").toBuilder().deviceId(deviceId).build()));
        List<LocalDateTime> times = List.of(start, end, deleted);

        collect(SETTINGS, ONE_HOUR, times, HR, "spo2");
        collectFor(boundPatient, SETTINGS, ONE_HOUR, times, HR, "spo2");

        assertThat(active()).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getParamValueStr).containsExactlyInAnyOrder(
                tuple(end, "72"), tuple(deleted, "73"));
        assertThat(records.findByPidAndIsDeletedFalse(boundPatient))
            .extracting(PatientMonitoringRecord::getEffectiveTime,
                PatientMonitoringRecord::getParamValueStr)
            .containsExactlyInAnyOrder(tuple(start, "71"), tuple(start, "98"));
    }

    @Test
    void nearestSampleCannotCrossBindingStartEndOrAnInterveningShortBinding() {
        long boundPatient = admit(2212L);
        admit(2213L);
        int deviceId = devices.save(DeviceInfo.builder().departmentId(DEPT)
            .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).deviceName("monitor-2213")
            .deviceSn("monitor-2213").isDeleted(false).build()).getId();
        LocalDateTime end = START.plusHours(1);
        LocalDateTime last = START.plusHours(2);
        bindings.saveAll(List.of(
            PatientDevice.builder().patientId(boundPatient).deviceId(deviceId)
                .bindingTime(START).unbindingTime(end).isDeleted(false).build(),
            PatientDevice.builder().patientId(boundPatient).deviceId(deviceId)
                .bindingTime(last.minusMinutes(6)).unbindingTime(last.minusMinutes(4))
                .isDeleted(false).build()));
        // 样本均带甲床号。08:00 和 09:00 左值跨界，选较远右值。
        // 09:54–09:56 的短暂绑定隔开了 09:52 和 10:00。
        samples.saveAll(List.of(
            sample(HR, START.minusMinutes(1), "71").toBuilder().deviceId(deviceId).build(),
            sample(HR, START.plusMinutes(7), "72").toBuilder().deviceId(deviceId).build(),
            sample(HR, end.minusMinutes(1), "73").toBuilder().deviceId(deviceId).build(),
            sample(HR, end.plusMinutes(7), "74").toBuilder().deviceId(deviceId).build(),
            sample(HR, last.minusMinutes(8), "75").toBuilder().deviceId(deviceId).build()));
        RecordTimeRange range = new RecordTimeRange(START, last.plusMinutes(1));

        collect(SETTINGS, range, List.of(), HR);
        collectFor(boundPatient, SETTINGS, range, List.of(), HR);

        assertThat(active()).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getParamValueStr).containsExactly(tuple(end, "74"));
        assertThat(records.findByPidAndIsDeletedFalse(boundPatient))
            .extracting(PatientMonitoringRecord::getEffectiveTime,
                PatientMonitoringRecord::getParamValueStr)
            .containsExactly(tuple(START, "72"));
    }

    private long admit(long patientKey) {
        departments.save(new RbacDepartment(DEPT, DEPT));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            patientKey, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT);
        patient.setAdmissionTime(START.minusHours(1));
        patient.setDischargeTime(null);
        pid = patients.save(patient).getId();
        bed = "device-bed-" + patientKey;
        beds.save(BedConfig.builder().departmentId(DEPT).hisBedNumber(patient.getHisBedNumber())
            .deviceBedNumber(bed).modifiedAt(START.minusHours(1))
            .displayBedNumber(bed).bedType(PatientEnums.BED_TYPE_FIXED)
            .isDeleted(false).build());
        return pid;
    }

    private DeviceData sample(String code, LocalDateTime time, String value) {
        return DeviceData.builder().departmentId(DEPT).deviceBedNumber(bed)
            .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).paramCode(code)
            .recordedAt(time).recordedStr(value).build();
    }

    private void collect(
        DeptMonitoringSettingsPB settings, RecordTimeRange range,
        List<LocalDateTime> customTimes, String... codes
    ) {
        collectFor(pid, settings, range, customTimes, codes);
    }

    private void collectFor(
        long patientId, DeptMonitoringSettingsPB settings, RecordTimeRange range,
        List<LocalDateTime> customTimes, String... codes
    ) {
        RecordQueryContext context = new RecordQueryContext(patientId, DEPT, "admin",
            MonitoringRecordPreparationPB.newBuilder().setSyncDeviceData(true).build());
        ObservationQuery query = new ObservationQuery(context, range);
        MonitoringGroupBetaPB.Builder group = MonitoringGroupBetaPB.newBuilder();
        for (String code : codes) {
            TypeEnumPB type = "temperature".equals(code) ? TypeEnumPB.FLOAT : TypeEnumPB.STRING;
            group.addParam(MonitoringParamPB.newBuilder().setCode(code).setValueMeta(
                ValueMetaPB.newBuilder().setValueType(type).setDecimalPlaces(1)));
        }
        List<MonitoringGroupBetaPB> groups = List.of(group.build());
        locks.execute(MonitoringRecordLocks.observation(query), () -> {
            collector.collect(query, settings, groups, customTimes);
            return null;
        });
    }

    private List<PatientMonitoringRecord> active() {
        return records.findByPidAndIsDeletedFalse(pid);
    }

    private static final String DEPT = "10040";
    private static final String HR = "heart_rate";
    private static final String NIBP = "nibp_s";
    private static final LocalDateTime START = LocalDateTime.of(2025, 8, 6, 8, 0);
    private static final RecordTimeRange ONE_HOUR = new RecordTimeRange(START, START.plusHours(1));
    private static final DeptMonitoringSettingsPB SETTINGS = DeptMonitoringSettingsPB.newBuilder()
        .setHourlyApproxSeconds(600).setParamApproxSeconds(1800)
        .addParamCodeToApprox(NIBP).build();

    @Autowired private BedConfigRepository beds;
    @Autowired private DeviceInfoRepository devices;
    @Autowired private PatientBedHistoryRepository changes;
    @Autowired private PatientDeviceRepository bindings;
    @Autowired private PatientRecordRepository patients;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private DeviceDataRepository samples;
    @Autowired private DeviceDataHourlyRepository hourly;
    @Autowired private DeviceDataHourlyApproxRepository approximate;
    @Autowired private DeviceRecordCollector collector;
    @Autowired private LockExecutor locks;
    @Autowired private StatsDayWindowResolver windows;
    @Autowired private PatientNursingReportRepository reports;
    @Autowired private PatientSnapshotRepository snapshots;
    @Autowired private SnapshotService snapshotService;
    @Autowired private JdbcTemplate jdbc;
    private long pid;
    private String bed;
}
