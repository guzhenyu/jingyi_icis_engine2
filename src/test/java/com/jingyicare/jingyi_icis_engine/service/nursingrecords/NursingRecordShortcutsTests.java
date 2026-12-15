package com.jingyicare.jingyi_icis_engine.service.nursingrecords;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.jingyicare.jingyi_icis_engine.entity.lis.PatientLisItem;
import com.jingyicare.jingyi_icis_engine.entity.lis.PatientLisResult;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingRecordShortcutsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingRecordShortcutsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NrShortcutMedExecPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedExeRecordSummaryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.BalanceParamRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisItemRepository;
import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisResultRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceRecordCollector;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class NursingRecordShortcutsTests extends TestsBase {
    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shortcutUsesRequestedRangeForResponseAndPersistsBothOverlappingStatsDays() {
        LocalDate previousDay = DAY.minusDays(1);
        PatientRecord patient = seedPatient(previousDay);
        long pid = patient.getId();
        LocalDateTime previousStart = at(previousDay, 8, 0);
        LocalDateTime beforeStart = at(DAY, 5, 59);
        LocalDateTime start = at(DAY, 6, 0);
        LocalDateTime inside = at(DAY, 7, 0);
        LocalDateTime end = at(DAY, 8, 0);
        LocalDateTime afterEnd = at(DAY, 11, 0);
        LocalDateTime nextStart = at(DAY.plusDays(1), 6, 0);
        addOutput(pid, previousStart, 10);
        addOutput(pid, beforeStart, 20);
        addOutput(pid, start, 30);
        addOutput(pid, inside, 40);
        addOutput(pid, end, 50);
        addOutput(pid, afterEnd, 60);
        addLisResult(patient, "范围前检验", beforeStart, "1.5");
        addLisResult(patient, "范围内检验", inside, "2.5");
        addLisResult(patient, "范围后检验", afterEnd, "3.5");

        MedExeRecordSummaryPB first = medExecution(1, "静脉", "药品一", start, 10);
        MedExeRecordSummaryPB second = medExecution(1, "静脉", "药品二", inside, 20);
        MedExeRecordSummaryPB third = medExecution(2, "口服", "药品三", start, 30);
        when(medicationReports.generateMedExeRecordSummaryList(
            eq(pid), eq(DEPT_ID), eq(start), eq(end), any(LocalDateTime.class), eq(false)))
            .thenReturn(List.of(third, second, first));
        RecordTimeRange readRange = new RecordTimeRange(previousStart, nextStart);
        MedicationIntakeService intake = AopTestUtils.getUltimateTargetObject(medication);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return invocation.callRealMethod();
        }).when(intake).refreshMedicationIntake(
            eq(pid), eq(DEPT_ID), eq(readRange), anyString(), isNull());

        GetNursingRecordShortcutsReq request = GetNursingRecordShortcutsReq.newBuilder()
            .setPid(pid).setQueryStartIso8601(iso(start)).setQueryEndIso8601(iso(end)).build();
        GetNursingRecordShortcutsResp response =
            webApi.getNursingRecordShortcuts(ProtoUtils.protoToJson(request));
        assertThat(response.getRt().getCode()).as("%s", response.getRt().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);

        // 响应仅汇总请求的时段，包含起点且排除终点。
        assertThat(response.getBalanceList()).filteredOn(group ->
            group.getBalanceRole() == MonEnums.BALANCE_TYPE_OUT).singleElement()
            .satisfies(group -> {
                assertThat(group.getSumMl()).isEqualTo(70d);
                assertThat(group.getParamRecordList()).extracting(
                    BalanceParamRecordPB::getParamCode, BalanceParamRecordPB::getSumMl)
                    .containsExactly(tuple(FIXED_OUTPUT, 70d));
            });
        assertThat(response.getMedExecList()).containsExactly(
            NrShortcutMedExecPB.newBuilder().setIntakeGroupId(1).setIntakeGroupName("静脉")
                .addMedExec(first).addMedExec(second).build(),
            NrShortcutMedExecPB.newBuilder().setIntakeGroupId(2).setIntakeGroupName("口服")
                .addMedExec(third).build());
        assertThat(response.getLisItemList()).singleElement().satisfies(item -> {
            assertThat(item.getLisItemName()).isEqualTo("范围内检验");
            assertThat(item.getAuthTimeIso8601()).isEqualTo(iso(inside));
            assertThat(item.getResultList()).singleElement().satisfies(result -> {
                assertThat(result.getLisResultCode()).isEqualTo(LIS_CODE);
                assertThat(result.getResultValue().getFloatVal()).isEqualTo(2.5f);
            });
        });

        verify(medicationReports).generateMedExeRecordSummaryList(
            eq(pid), eq(DEPT_ID), eq(start), eq(end), any(LocalDateTime.class), eq(false));
        verify(intake).refreshMedicationIntake(
            eq(pid), eq(DEPT_ID), eq(readRange), anyString(), isNull());
        DeviceRecordCollector collector = AopTestUtils.getUltimateTargetObject(deviceCollector);
        verifyNoInteractions(collector);

        // 两个相交的统计日各自包含当日的完整数据，小时统计只写一份。
        assertDailyOutput(pid, previousDay, 100);
        assertDailyOutput(pid, DAY, 180);
        assertThat(records.findByPidAndParamCodeAndEffectiveTimeRange(
            pid, MonEnums.NET_HOURLY_OUT_CODE, previousStart, nextStart))
            .extracting(PatientMonitoringRecord::getEffectiveTime,
                record -> ProtoUtils.decodeMonitoringValue(record.getParamValue())
                    .getValue().getFloatVal())
            .containsExactlyInAnyOrder(tuple(previousStart, 10f), tuple(beforeStart, 20f),
                tuple(start, 30f), tuple(inside, 40f), tuple(end, 50f), tuple(afterEnd, 60f));
    }

    private PatientRecord seedPatient(LocalDate previousDay) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        departments.save(new RbacDepartment(DEPT_ID, DEPT_ID));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(DEPT_ID)), () -> {
            deptMonMetaService.initDept(DEPT_ID);
            return null;
        });
        shifts.saveAll(List.of(shift(previousDay, 8), shift(DAY, 6)));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            613L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT_ID);
        patient.setAdmissionTime(at(previousDay, 0, 0));
        patient.setDischargeTime(null);
        return patients.save(patient);
    }

    private BalanceStatsShift shift(LocalDate date, int startHour) {
        LocalDateTime midnight = at(date, 0, 0);
        return BalanceStatsShift.builder().deptId(DEPT_ID).startHour(startHour)
            .monStartHour(8).halfDayShiftHours(12).effectiveTime(midnight)
            .isDeleted(false).modifiedAt(midnight).build();
    }

    private void addOutput(long pid, LocalDateTime utc, float value) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(DEPT_ID).setParamCode(FIXED_OUTPUT)
            .setRecordedAtIso8601(iso(utc)).setValue(GenericValuePB.newBuilder().setFloatVal(value))
            .build();
        assertThat(webApi.addPatientMonitoringRecord(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private void addLisResult(
        PatientRecord patient, String itemName, LocalDateTime utc, String value
    ) {
        String reportId = DEPT_ID + "-" + itemName;
        lisItems.save(PatientLisItem.builder().reportId(reportId).hisPid(patient.getHisPatientId())
            .lisItemName(itemName).authTime(utc).build());
        lisResults.save(PatientLisResult.builder().reportId(reportId).externalParamCode(LIS_CODE)
            .externalParamName("检验结果").resultStr(value).unit("mmol/L")
            .authTime(utc).modifiedAt(utc).isDeleted(false).build());
    }

    private MedExeRecordSummaryPB medExecution(
        int groupId, String groupName, String drug, LocalDateTime utc, double ml
    ) {
        return MedExeRecordSummaryPB.newBuilder().setIntakeGroupId(groupId)
            .setIntakeGroupName(groupName).setDosageGroupDisplayName(drug)
            .setStartTimeIso8601(iso(utc)).setIntakeMl(ml).build();
    }

    private void assertDailyOutput(long pid, LocalDate date, float total) {
        PatientMonitoringRecordStatsDaily day = dailyStats
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(date, 0, 0)).orElseThrow();
        assertThat(ProtoUtils.decodeGenericValue(day.getParamValue()).getFloatVal())
            .isEqualTo(total);
    }

    private LocalDateTime at(LocalDate date, int hour, int minute) {
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, minute), config.getZoneId());
    }

    private String iso(LocalDateTime utc) {
        return TimeUtils.toIso8601String(utc, config.getZoneId());
    }

    private static final String DEPT_ID = "nursing-shortcut-v1-test";
    private static final String FIXED_OUTPUT = "test_param3_out";
    private static final String LIS_CODE = "nursing-shortcut-v1-lis-result";
    private static final LocalDate DAY = LocalDate.of(2025, 1, 19);

    @Autowired private Config config;
    @Autowired private WebApiService webApi;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
    @Autowired private PatientLisItemRepository lisItems;
    @Autowired private PatientLisResultRepository lisResults;
    @MockBean private MedicationIntakeReportReader medicationReports;
    @SpyBean private MedicationIntakeService medication;
    @SpyBean private DeviceRecordCollector deviceCollector;
}
