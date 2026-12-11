package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportResult;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

class StandardMonitoringReportGeneratorTests {
    @Test
    void preparesBothLayoutsBeforeLockingAndBuildingTheReport() {
        LocalDateTime start = LocalDateTime.of(2025, 9, 18, 8, 0);
        PatientRecord patient = new PatientRecord();
        patient.setId(42L);
        patient.setDeptId("icu");
        MonitoringReportRequest request = MonitoringReportRequest.builder()
            .rawRequestJson("{}").reportPath("report.pdf").patientRecord(patient)
            .shiftStartTime(start).balanceReport(true).build();
        GetPatientMonitoringGroupsResp headerLayout = GetPatientMonitoringGroupsResp.newBuilder()
            .setRt(ok).addMonitoringGroup(MonitoringGroupBetaPB.newBuilder().setId(10)).build();
        List<MonitoringGroupBetaPB> recordGroups =
            List.of(MonitoringGroupBetaPB.newBuilder().setId(20).build());
        PatientMonitoringService.PreparedMonitoringRecordsQuery recordLayout =
            new PatientMonitoringService.PreparedMonitoringRecordsQuery(42L, "icu",
                MonEnums.GROUP_TYPE_BALANCE, start, start.plusHours(4), false,
                recordGroups, recordGroups, "admin");
        GetPatientMonitoringRecordsResp recordResponse =
            GetPatientMonitoringRecordsResp.newBuilder().setRt(ok).build();
        when(metadata.getPatientMonitoringGroupsForNursingReport("{}")).thenReturn(headerLayout);
        when(records.prepareMonitoringRecordsQuery("{}"))
            .thenReturn(new Pair<>(StatusCode.OK, recordLayout));
        when(records.collectMonitoringRecordsWithMedicationLock(recordLayout))
            .thenReturn(recordResponse);
        when(renderer.generateMonitoringReport(
            "report.pdf", start, true, patient, headerLayout, recordResponse))
            .thenReturn(new Pair<>(StatusCode.OK, 90));
        TransactionStatus transaction = new SimpleTransactionStatus();
        when(transactionManager.getTransaction(any())).thenReturn(transaction);
        String medicationKey = LockKeys.medicationOrderGroup(recordLayout.pid());
        String monitoringKey = LockKeys.patientMonitoringRecord(recordLayout.pid());
        String reportKey = LockKeys.patientNursingReport(recordLayout.pid());
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class), eq(medicationKey)))
            .thenReturn(medicationKey);
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class), eq(monitoringKey)))
            .thenReturn(monitoringKey);
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class), eq(reportKey)))
            .thenReturn(reportKey);

        MonitoringReportResult result = createGenerator().generate(request);

        assertThat(result.getReturnCode().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(result.getRotationDegree()).isEqualTo(90);
        InOrder order = inOrder(metadata, records, transactionManager, jdbcTemplate, renderer);
        order.verify(metadata).getPatientMonitoringGroupsForNursingReport("{}");
        order.verify(records).prepareMonitoringRecordsQuery("{}");
        order.verify(transactionManager).getTransaction(any());
        order.verify(jdbcTemplate).queryForObject(anyString(), eq(String.class), eq(medicationKey));
        order.verify(jdbcTemplate).queryForObject(anyString(), eq(String.class), eq(monitoringKey));
        order.verify(jdbcTemplate).queryForObject(anyString(), eq(String.class), eq(reportKey));
        order.verify(records).collectMonitoringRecordsWithMedicationLock(recordLayout);
        order.verify(renderer).generateMonitoringReport(
            "report.pdf", start, true, patient, headerLayout, recordResponse);
        order.verify(transactionManager).commit(transaction);
    }

    @Test
    void stopsBeforeRecordLayoutWhenHeaderLayoutFails() {
        ReturnCode error = ReturnCode.newBuilder().setCode(StatusCode.PATIENT_NOT_FOUND_VALUE)
            .build();
        when(metadata.getPatientMonitoringGroupsForNursingReport("{}")).thenReturn(
            GetPatientMonitoringGroupsResp.newBuilder().setRt(error).build());

        MonitoringReportResult result = createGenerator().generate(
            MonitoringReportRequest.builder().rawRequestJson("{}").build());

        assertThat(result.getReturnCode()).isEqualTo(error);
        verifyNoInteractions(records, renderer, transactionManager, jdbcTemplate);
    }

    private StandardMonitoringReportGenerator createGenerator() {
        Config.Builder config = Config.newBuilder();
        config.getTextBuilder().addStatusCodeMsg("ok");
        ConfigProtoService protoService = new ConfigProtoService(config.build(), null, null, null);
        return new StandardMonitoringReportGenerator(
            protoService, metadata, records, renderer,
            new LockExecutor(transactionManager, jdbcTemplate));
    }

    private final PatientMonMetaService metadata = mock(PatientMonMetaService.class);
    private final PatientMonitoringService records = mock(PatientMonitoringService.class);
    private final MonitoringReportService renderer = mock(MonitoringReportService.class);
    private final PlatformTransactionManager transactionManager =
        mock(PlatformTransactionManager.class);
    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final ReturnCode ok = ReturnCode.newBuilder().setCode(StatusCode.OK_VALUE).build();
}
