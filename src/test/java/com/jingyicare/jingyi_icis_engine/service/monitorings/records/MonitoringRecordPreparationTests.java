package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecordStat;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringTimePoint;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringCodeRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringRecordValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceRecordCollector;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.testutils.MedicationTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class MonitoringRecordPreparationTests extends TestsBase {
    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        collector = AopTestUtils.getUltimateTargetObject(deviceCollector);
        start = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2025, 1, 19, 12, 0), config.getZoneId());
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(ints = {MonEnums.GROUP_TYPE_BALANCE, MonEnums.GROUP_TYPE_MONITORING})
    void missingOrIncompatiblePreparationIsRejectedBeforeAnyWrites(int groupType) {
        long pid = seedCompletedMedication(640 + groupType);
        boolean balance = groupType == MonEnums.GROUP_TYPE_BALANCE;
        GetPatientMonitoringRecordsReq missing = request(pid, groupType, false, false)
            .toBuilder().clearPreparation().build();
        GetPatientMonitoringRecordsReq wrongSource = request(pid, groupType, balance, !balance);
        GetPatientMonitoringRecordsReq both = request(pid, groupType, true, true);
        for (GetPatientMonitoringRecordsReq query : List.of(missing, wrongSource, both)) {
            assertThat(webApi.getPatientMonitoringRecords(ProtoUtils.protoToJson(query))
                .getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE.getNumber());
        }
        verifyNoInteractions(collector);
        assertThat(patientGroups.findByPid(pid)).isEmpty();
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"syncDeviceData", "sync_device_data"})
    void bothQueriesRejectLegacyTopLevelDeviceFlag(String field) {
        String json = "{\"%s\":true}".formatted(field);
        assertThat(webApi.getPatientMonitoringRecords(json).getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(webApi.getPatientMonitoringGroups(json).getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
    }

    @Test
    void groupQueryRejectsRecordPreparation() {
        assertThat(webApi.getPatientMonitoringGroups("{\"preparation\":{}}").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
    }

    @Test
    void openingAndRefreshingObservationsLeaveStoredMedicationUntouched() {
        long pid = seedCompletedMedication(645);
        // 用药执行已完成 20 ml。普通观察无论是否同步设备，都应保留已登记的 11 ml。
        PatientMonitoringRecord stored = records.save(
            record(pid, MEDICATION_CODE, "medication", start, 11));
        String open = ProtoUtils.protoToJson(
            request(pid, MonEnums.GROUP_TYPE_MONITORING, false, false));
        assertThat(webApi.getPatientMonitoringRecords(open).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        verifyNoInteractions(collector);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).containsExactly(stored);

        doAnswer(call -> {
            saveDeviceSample(pid);
            return null;
        }).when(collector).collect(any(), any(), any(), any());
        String refresh = ProtoUtils.protoToJson(
            request(pid, MonEnums.GROUP_TYPE_MONITORING, true, false));
        assertThat(webApi.getPatientMonitoringRecords(refresh).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        verify(collector).collect(any(), any(), any(), any());
        assertThat(records.findByPidAndIsDeletedFalse(pid)).hasSize(2)
            .contains(stored)
            .extracting(PatientMonitoringRecord::getMonitoringParamCode)
            .containsExactlyInAnyOrder(MEDICATION_CODE, OBSERVATION_CODE);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"643, false, 11", "644, true, 20"})
    void balanceOnlyRefreshesMedicationAndIncludesStoredDeviceValues(
        long patientKey, boolean medication, float medicationTotal
    ) {
        long pid = seedCompletedMedication(patientKey);
        records.saveAll(List.of(
            record(pid, DEVICE_CODE, "dev-1", start, 10),
            record(pid, MEDICATION_CODE, "medication", start, 11),
            record(pid, DEVICE_CODE, "manual", start.plusHours(2), 30)));

        String json = ProtoUtils.protoToJson(
            request(pid, MonEnums.GROUP_TYPE_BALANCE, false, medication));
        // 两个普通 bool 均为 false 时，序列化后仍有显式的空准备对象。
        if (!medication) {
            assertThat(json.replaceAll("\\s", "")).contains("\"preparation\":{}");
        }
        GetPatientMonitoringRecordsResp response = webApi.getPatientMonitoringRecords(json);
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        verifyNoInteractions(collector);
        List<MonitoringCodeRecordsPB> intake = response.getGroupRecords(0).getCodeRecordsList();
        assertThat(intake).extracting(MonitoringCodeRecordsPB::getParamCode)
            .containsExactly(DEVICE_CODE, MEDICATION_CODE, MonEnums.PARAM_CODE_SUMMARY);
        assertThat(intake.getFirst().getRecordValueList())
            .extracting(value -> value.getValue().getFloatVal())
            .containsExactly(10f, 10f);
        assertThat(intake.get(1).getRecordValueList())
            .extracting(value -> value.getValue().getFloatVal())
            .containsExactly(medicationTotal, medicationTotal);
        assertThat(intake.getLast().getRecordValueList().getLast().getValue().getFloatVal())
            .isEqualTo(10f + medicationTotal);

        // 页面右端点处另有手工入量，仅计入完整统计日。
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid))
            .filteredOn(row -> MonEnums.DAILY_TOTAL_INTAKE_CODE.equals(
                row.getMonitoringParamCode()))
            .singleElement().satisfies(row ->
                assertThat(ProtoUtils.decodeGenericValue(row.getParamValue()).getFloatVal())
                    .isEqualTo(10f + medicationTotal + 30f));
        assertThat(records.findByPidAndEffectiveTimeRange(pid, start, start.plusHours(2)))
            .filteredOn(row -> row.getMonitoringParamCode().equals(MEDICATION_CODE))
            .singleElement().satisfies(row ->
                assertThat(ProtoUtils.decodeMonitoringValue(row.getParamValue())
                    .getValue().getFloatVal()).isEqualTo(medicationTotal));
    }

    @Test
    void reportSelectsItsWindowBeforeInitializingPatientGroups() {
        long pid = seedCompletedMedication(664);
        LocalDateTime dayStart = start.minusHours(4);
        LocalDateTime dayEnd = TimeUtils.getUtcFromLocalDateTime(
            TimeUtils.getLocalDateTimeFromUtc(dayStart, config.getZoneId()).plusDays(1),
            config.getZoneId());
        StatsDayWindow day = new StatsDayWindow(
            TimeUtils.getLocalMidnightUtc(dayStart, config.getZoneId()),
            start, dayEnd.plusHours(4), dayStart, dayEnd, 8, 12, 12);

        BalanceQuery balanceQuery = BalanceQuery.forMedicationStatsDay(pid, DEPT, "admin", day);
        assertThat(balanceQuery.context().preparation().getSyncMedicationIntake()).isTrue();
        assertThat(balanceQuery.context().preparation().getSyncDeviceData()).isFalse();
        assertThat(balanceQuery.requestRange()).isEqualTo(new RecordTimeRange(dayStart, dayEnd));
        assertThat(balanceQuery.statsDays()).containsExactly(day);
        assertThat(patientGroups.findByPid(pid)).isEmpty();

        PatientMonMetaService.BalanceGroups groups =
            patientMetadata.loadBalanceGroups(balanceQuery, balanceQuery.readRange());
        assertThat(patientGroups.findByPidAndIsDeletedFalse(pid)).isNotEmpty();
        assertThat(groups.displayGroups()).isNotEmpty().isEqualTo(groups.statsGroups());
        assertThatThrownBy(() -> groups.statsGroups().clear())
            .isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(collector);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @Test
    void reportSyncsOnlyMedicationAndStoresTheSelectedBalanceDay() {
        long pid = seedCompletedMedication(663);
        String zone = config.getZoneId();
        LocalDateTime end = TimeUtils.getUtcFromLocalDateTime(
            TimeUtils.getLocalDateTimeFromUtc(start, zone).plusDays(1), zone);
        // 观察窗口晚一小时，误用时会漏掉首小时并纳入次日的记录。
        StatsDayWindow day = new StatsDayWindow(TimeUtils.getLocalMidnightUtc(start, zone),
            start.plusHours(1), end.plusHours(1), start, end, 12, 13, 12);
        records.saveAll(List.of(
            record(pid, DEVICE_CODE, "manual", end.minusHours(1), 15),
            record(pid, DEVICE_CODE, "manual", start, 10),
            record(pid, DEVICE_CODE, "manual", end, 40)));
        List<MonitoringGroupBetaPB> balanceGroups = deptMetadata.listDeptMonitoringGroups(
            DEPT, MonEnums.GROUP_TYPE_BALANCE, List.of(), false);

        BalanceQuery query = BalanceQuery.forMedicationStatsDay(pid, DEPT, "admin", day);
        lockExecutor.execute(MonitoringRecordLocks.balance(query), () -> {
            BalanceCalculationInput input =
                balanceStats.calculateAndStore(query, balanceGroups).input();
            assertThat(input.range()).isEqualTo(new RecordTimeRange(start, end));
            assertThat(input.groups()).isEqualTo(balanceGroups);
            assertThat(input.recordsByCode().get(DEVICE_CODE))
                .extracting(MonitoringRecordFact::effectiveTime)
                .containsExactly(start, end.minusHours(1));
            assertThat(input.recordsByCode().get(MEDICATION_CODE))
                .singleElement().satisfies(row ->
                    assertThat(row.value().getValue().getFloatVal()).isEqualTo(20f));
            return null;
        });

        verifyNoInteractions(collector);
        assertThat(records.findByPidAndIsDeletedFalse(pid))
            .filteredOn(row -> MonEnums.NET_HOURLY_IN_CODE.equals(row.getMonitoringParamCode()))
            .extracting(PatientMonitoringRecord::getEffectiveTime,
                row -> ProtoUtils.decodeMonitoringValue(row.getParamValue())
                    .getValue().getFloatVal())
            .containsExactlyInAnyOrder(tuple(start, 30f), tuple(end.minusHours(1), 15f));
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid))
            .filteredOn(row -> MonEnums.DAILY_TOTAL_INTAKE_CODE.equals(
                row.getMonitoringParamCode()))
            .singleElement().satisfies(row -> {
                assertThat(row.getEffectiveTime()).isEqualTo(day.dayMidnightUtc());
                assertThat(ProtoUtils.decodeGenericValue(row.getParamValue()).getFloatVal())
                    .isEqualTo(45f);
            });
    }

    @Test
    void callerRollbackUndoesMedicationAndStatisticsButKeepsPreparedGroups() {
        long pid = seedCompletedMedication(667);
        LocalDateTime end = start.plusDays(1);
        StatsDayWindow day = new StatsDayWindow(
            TimeUtils.getLocalMidnightUtc(start, config.getZoneId()),
            start, end, start, end, 12, 12, 12);
        BalanceQuery query = BalanceQuery.forMedicationStatsDay(pid, DEPT, "admin", day);
        PatientMonMetaService.BalanceGroups layout =
            patientMetadata.loadBalanceGroups(query, query.readRange());

        assertThatThrownBy(() -> balanceStats.calculateForDisplay(query, layout))
            .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> lockExecutor.execute(MonitoringRecordLocks.balance(query), () -> {
            balanceStats.calculateForDisplay(query, layout);
            assertThat(records.findByPidAndIsDeletedFalse(pid))
                .extracting(PatientMonitoringRecord::getMonitoringParamCode)
                .contains(MEDICATION_CODE, MonEnums.NET_HOURLY_IN_CODE);
            assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isNotEmpty();
            throw new IllegalStateException("模拟读取统计后调用方失败");
        })).isInstanceOf(IllegalStateException.class).hasMessage("模拟读取统计后调用方失败");

        assertThat(patientGroups.findByPidAndIsDeletedFalse(pid)).isNotEmpty();
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @Test
    void failedDeviceCollectionReturnsItsBusinessCodeWithoutWriting() {
        long pid = seedCompletedMedication(646);
        doThrow(new DeviceRecordCollector.CollectionFailure(StatusCode.INVALID_TIME_RANGE))
            .when(collector).collect(any(), any(), any(), any());
        String json = ProtoUtils.protoToJson(
            request(pid, MonEnums.GROUP_TYPE_MONITORING, true, false));

        assertThat(webApi.getPatientMonitoringRecords(json).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
        verify(collector).collect(any(), any(), any(), any());
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @Test
    void failedDeviceCollectionRollsBackSavedRecordsBeforeRetry() {
        long pid = seedCompletedMedication(649);
        doAnswer(call -> {
            saveDeviceSample(pid);
            assertThat(records.findByPidAndIsDeletedFalse(pid))
                .extracting(PatientMonitoringRecord::getMonitoringParamCode)
                .containsExactly(OBSERVATION_CODE);
            throw new DeviceRecordCollector.CollectionFailure(StatusCode.PATIENT_NOT_FOUND);
        }).doAnswer(call -> {
            saveDeviceSample(pid);
            return null;
        }).when(collector).collect(any(), any(), any(), any());
        String json = ProtoUtils.protoToJson(
            request(pid, MonEnums.GROUP_TYPE_MONITORING, true, false));

        assertThat(webApi.getPatientMonitoringRecords(json).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_NOT_FOUND_VALUE);
        assertThat(records.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();

        assertThat(webApi.getPatientMonitoringRecords(json).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        verify(collector, times(2)).collect(any(), any(), any(), any());
        assertThat(records.findByPidAndIsDeletedFalse(pid))
            .extracting(PatientMonitoringRecord::getMonitoringParamCode,
                row -> ProtoUtils.decodeMonitoringValue(row.getParamValue())
                    .getValue().getFloatVal())
            .containsExactly(tuple(OBSERVATION_CODE, 5f));
    }

    @Test
    void readersRespectTimeBoundariesWithoutPreparingRecordsOrWritingStatistics() {
        long pid = seedCompletedMedication(650);
        LocalDateTime end = start.plusHours(1);
        LocalDateTime left = start.minusMinutes(5);
        LocalDateTime right = end.plusMinutes(10);
        List<PatientMonitoringRecord> stored = records.saveAll(List.of(
            record(pid, DEVICE_CODE, "dev-1", left, 10),
            record(pid, MEDICATION_CODE, "medication", start, 11),
            record(pid, DEVICE_CODE, "manual", end, 30),
            record(pid, DEVICE_CODE, "manual", right, 40)));
        List<PatientMonitoringTimePoint> points = timePoints.saveAll(List.of(right, left).stream()
            .map(time -> PatientMonitoringTimePoint.builder().pid(pid).deptId(DEPT)
                .timePoint(time).isDeleted(false).modifiedAt(start).build()).toList());
        PatientNursingReport report = reports.save(PatientNursingReport.builder().pid(pid)
            .effectiveTimeMidnight(TimeUtils.getLocalMidnightUtc(start, config.getZoneId()))
            .latestDataTime(start).lastProcessedAt(start).build());

        transactions.executeWithoutResult(status -> {
            RecordTimeRange range = new RecordTimeRange(left, right);
            // 布局的时点查询包含右端点，记录查询为半开区间。
            assertThat(observations.listTimePoints(pid, range))
                .extracting(PatientMonitoringTimePoint::getId)
                .containsExactly(points.getLast().getId(), points.getFirst().getId());
            assertThat(observations.read(pid, range))
                .containsExactlyInAnyOrderElementsOf(stored.subList(0, 3));
            MonitoringGroupBetaPB group = MonitoringGroupBetaPB.newBuilder().setId(8)
                .addParam(MonitoringParamPB.newBuilder().setCode(MEDICATION_CODE))
                .addParam(MonitoringParamPB.newBuilder().setCode(DEVICE_CODE)).build();
            List<MonitoringGroupRecordsPB> result = observations.readGroups(
                pid, range, List.of(group, group.toBuilder().setId(3).build()));
            assertThat(result).extracting(MonitoringGroupRecordsPB::getDeptMonitoringGroupId)
                .containsExactly(8, 3);
            for (MonitoringGroupRecordsPB row : result) {
                assertThat(row.getCodeRecordsList())
                    .extracting(MonitoringCodeRecordsPB::getParamCode)
                    .containsExactly(MEDICATION_CODE, DEVICE_CODE);
                assertThat(row.getCodeRecords(1).getRecordValueList())
                    .extracting(MonitoringRecordValPB::getId)
                    .containsExactly(stored.get(0).getId(), stored.get(2).getId());
            }
            assertThat(balances.read(pid, new RecordTimeRange(start, end),
                List.of(MEDICATION_CODE)))
                .containsExactly(MonMapper.toMonitoringRecordFact(stored.get(1)));
        });

        assertThat(records.findByPidAndIsDeletedFalse(pid))
            .containsExactlyInAnyOrderElementsOf(stored);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
        assertThat(dailyStats.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(reports.findByPid(pid)).containsExactly(report);
    }

    @Test
    void deletingTheLastVisibleMinuteRemovesAllItsLegacyLayoutRowsButKeepsValues() {
        long pid = seedCompletedMedication(666);
        LocalDateTime end = start.plusMinutes(15);
        List<PatientMonitoringTimePoint> saved = timePoints.saveAll(List.of(
            end.plusSeconds(10), end.plusSeconds(30), end.plusMinutes(1)).stream()
            .map(time -> PatientMonitoringTimePoint.builder().pid(pid).deptId(DEPT)
                .timePoint(time).isDeleted(false).modifiedAt(start).build()).toList());
        PatientMonitoringRecord value = records.save(record(pid, DEVICE_CODE, "", end, 70));
        RecordTimeRange range = new RecordTimeRange(start, end);
        transactions.executeWithoutResult(status ->
            assertThat(observations.listTimePoints(pid, range)).containsExactly(saved.getFirst()));

        assertThat(writer.deleteTimePoint(saved.getFirst().getId(), "admin").getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(timePoints.findByPidAndIsDeletedFalse(pid)).containsExactly(saved.getLast());
        assertThat(records.findByPidAndIsDeletedFalse(pid)).containsExactly(value);
    }

    @Test
    void observationShowsManualValueForLegacyMinuteCollisionsWithoutChangingStoredRows() {
        long pid = seedCompletedMedication(665);
        LocalDateTime next = start.plusMinutes(1);
        List<PatientMonitoringRecord> stored = records.saveAll(List.of(
            record(pid, DEVICE_CODE, "dev-1", start, 70),
            record(pid, DEVICE_CODE, "", start.plusSeconds(30), 71),
            record(pid, DEVICE_CODE, "manual", next, 72),
            record(pid, DEVICE_CODE, "dev-1", next.plusSeconds(30), 73)));
        MonitoringGroupBetaPB group = MonitoringGroupBetaPB.newBuilder().setId(8)
            .addParam(MonitoringParamPB.newBuilder().setCode(DEVICE_CODE)).build();

        transactions.executeWithoutResult(status -> {
            RecordTimeRange range = new RecordTimeRange(start, next.plusMinutes(1));
            List<MonitoringGroupRecordsPB> result = observations.readGroups(
                pid, range, List.of(group));
            assertThat(result.getFirst().getCodeRecords(0).getRecordValueList())
                .extracting(MonitoringRecordValPB::getId)
                .containsExactly(stored.get(1).getId(), stored.get(2).getId());
            assertThat(observations.read(pid, range)).containsExactlyElementsOf(stored);
        });
    }

    @Test
    void deviceAndScoreCannotOccupyDedicatedSlotsOrReplaceMedication() {
        long pid = seedCompletedMedication(662);
        PatientMonitoringRecord stored = records.save(
            record(pid, DEVICE_CODE, "medication", start, 20));
        lockExecutor.execute(MonitoringRecordLocks.observationWrite(pid), () -> {
            writer.saveDeviceRecords(pid, List.of(
                record(pid, MEDICATION_CODE, "dev-1", start, 10)));
            assertThat(writer.saveScoreRecord(1L,
                record(pid, MEDICATION_CODE, "", start.plusHours(1), 10))).isFalse();
            assertThat(writer.saveScoreRecord(1L,
                record(pid, DEVICE_CODE, "", start, 10))).isFalse();
            assertThat(writer.deleteScoreRecord(
                1L, pid, DEVICE_CODE, start, "admin", start)).isFalse();
            return null;
        });
        assertThat(records.findByPidAndIsDeletedFalse(pid)).containsExactly(stored);
        assertThat(records.findByPidAndIsDeletedTrue(pid)).isEmpty();
    }

    private long seedCompletedMedication(long patientKey) {
        departments.save(new RbacDepartment(DEPT, DEPT));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(DEPT)), () -> {
            metadata.initDept(DEPT);
            return null;
        });
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            patientKey, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT);
        patient.setAdmissionTime(start.minusDays(1));
        patient.setDischargeTime(null);
        long pid = patients.save(patient).getId();
        String route = "pump-" + pid;
        routes.save(MedicationTestUtils.newAdministrationRoute(DEPT, route, route, true,
            MedicationOrderEnums.ADMINISTRATION_ROUTE_GROUP_INFUSION_PUMP,
            config.getMedication().getIntakeTypes().getIntakeType(1).getId(), true));
        MedicationTestUtils meds = new MedicationTestUtils(config.getMedication(), frequencies);
        MedicationOrderGroup group = groups.save(meds.newMedicationOrderGroup(
            patient.getHisPatientId(), pid, "prep-" + pid, List.of(), patient.getHisMrn(),
            "doctor", "doctor", DEPT, "西药", "已开立", start, null, null,
            MedicationOrderEnums.VALIDITY_NORMAL, MedicationDosageGroupPB.getDefaultInstance(),
            MedicationOrderEnums.DURATION_ONE_TIME, "", start, null, route, route, start));
        MedicationExecutionRecord execution = executions.save(meds.newMedicationExecutionRecord(
            group.getId(), group.getGroupId(), pid, start, start, start.plusMinutes(30), false,
            null, null, null, true, route, route, true, "admin", start));
        executionStats.save(MedicationExecutionRecordStat.builder().groupId(group.getId())
            .exeRecordId(execution.getId()).statsTime(start).consumedMl(20d).isFinal(true).build());
        return pid;
    }

    private GetPatientMonitoringRecordsReq request(
        long pid, int groupType, boolean syncDevice, boolean syncMedication
    ) {
        return GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(pid).setDeptId(DEPT).setGroupType(groupType)
            .setPreparation(MonitoringRecordPreparationPB.newBuilder()
                .setSyncDeviceData(syncDevice).setSyncMedicationIntake(syncMedication))
            .setQueryStartIso8601(TimeUtils.toIso8601String(start, config.getZoneId()))
            .setQueryEndIso8601(TimeUtils.toIso8601String(start.plusHours(2), config.getZoneId()))
            .build();
    }

    private void saveDeviceSample(long pid) {
        writer.saveDeviceRecords(pid, List.of(
            record(pid, OBSERVATION_CODE, "dev-1", start.plusHours(1), 5)));
    }

    private PatientMonitoringRecord record(
        long pid, String code, String source, LocalDateTime time, int ml
    ) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(ml)).build();
        return PatientMonitoringRecord.builder().pid(pid).deptId(DEPT).monitoringParamCode(code)
            .source(source).effectiveTime(time).paramValue(ProtoUtils.encodeMonitoringValue(value))
            .paramValueStr(Integer.toString(ml)).unit("ml").modifiedBy("admin")
            .modifiedAt(start).build();
    }

    private static final String DEPT = "monitoring-preparation";
    private static final String OBSERVATION_CODE = "test_param5_in";
    private static final String DEVICE_CODE = "test_param1_in";
    private static final String MEDICATION_CODE = "intravenous_intake";

    @Autowired private Config config;
    @Autowired private WebApiService webApi;
    @Autowired private TransactionTemplate transactions;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private PatientMonMetaService patientMetadata;
    @Autowired private BalanceStatsService balanceStats;
    @Autowired private DeptMonMetaReader deptMetadata;
    @Autowired private DeptMonMetaService metadata;
    @Autowired private ObservationRecordReader observations;
    @Autowired private BalanceRecordReader balances;
    @Autowired private PatientRecordWriter writer;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringGroupRepository patientGroups;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringTimePointRepository timePoints;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
    @Autowired private PatientNursingReportRepository reports;
    @Autowired private AdministrationRouteRepository routes;
    @Autowired private MedicationFrequencyRepository frequencies;
    @Autowired private MedicationOrderGroupRepository groups;
    @Autowired private MedicationExecutionRecordRepository executions;
    @Autowired private MedicationExecutionRecordStatRepository executionStats;
    @SpyBean private DeviceRecordCollector deviceCollector;
    private DeviceRecordCollector collector;
    private LocalDateTime start;
}
