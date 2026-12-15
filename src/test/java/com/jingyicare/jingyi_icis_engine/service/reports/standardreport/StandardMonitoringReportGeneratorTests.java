package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.ObservationRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceRecordMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStatsService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientService;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportResult;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;

class StandardMonitoringReportGeneratorTests {
    @Test
    void sharesObservationLayoutAndReadsOnlyGroupRecordsWithGraceUnderTheMonitoringLock() {
        MonitoringReportRequest request = observationReport();
        ObservationQuery query = new ObservationQuery(new RecordQueryContext(
            42L, "icu", "admin", MonitoringRecordPreparationPB.getDefaultInstance()),
            new RecordTimeRange(observationStart, observationStart.plusHours(4)));
        when(metadata.loadObservationGroups(query, MonEnums.GROUP_TYPE_MONITORING))
            .thenReturn(layout);
        when(settings.getDeptMonitoringSettings("icu")).thenReturn(
            DeptMonitoringSettingsPB.newBuilder().setHeadCustomTimePointGraceMinutes(5)
                .setTailCustomTimePointGraceMinutes(10).build());
        RecordTimeRange readRange = new RecordTimeRange(observationStart.minusMinutes(5),
            observationStart.plusHours(4).plusMinutes(10));
        when(observations.readGroups(42L, readRange, layout)).thenReturn(values);
        when(renderer.generateMonitoringReport(
            "report.pdf", observationStart, request.getPatientRecord(), layout, values))
            .thenReturn(rendered);
        String monitoringKey = LockKeys.patientMonitoringRecord(42L);
        prepareTransaction(monitoringKey);

        MonitoringReportResult result = createGenerator().generate(request);

        assertThat(result).isSameAs(rendered);
        InOrder order = inOrder(metadata, settings, observations, transactionManager,
            jdbcTemplate, renderer);
        order.verify(metadata).loadObservationGroups(query, MonEnums.GROUP_TYPE_MONITORING);
        order.verify(transactionManager).getTransaction(any());
        order.verify(jdbcTemplate).queryForObject(anyString(), eq(String.class), eq(monitoringKey));
        order.verify(settings).getDeptMonitoringSettings("icu");
        order.verify(observations).readGroups(42L, readRange, layout);
        order.verify(renderer).generateMonitoringReport(
            "report.pdf", observationStart, request.getPatientRecord(), layout, values);
        order.verify(transactionManager).commit(transaction);
        verifyNoMoreInteractions(metadata, observations);
        verifyNoInteractions(statsDayWindowResolver, patientService, balances, mapper, params);
    }

    @Test
    void preparesOneBalanceLayoutForSelectedLocalDateBeforeTakingWriteLocks() {
        MonitoringReportRequest request = balanceReport();
        PatientRecord patient = request.getPatientRecord();
        RecordQueryContext context = new RecordQueryContext(
            42L, "icu", "admin", RecordQueryContext.MEDICATION_ONLY);
        BalanceQuery query = BalanceQuery.forStatsDay(context, dayWindow);
        PatientMonMetaService.BalanceGroups groups =
            PatientMonMetaService.BalanceGroups.shared(layout);
        BalanceStats stats = mock(BalanceStats.class);
        Map<String, MonitoringParamPB> dictionary = Map.of("test",
            MonitoringParamPB.newBuilder().setCode("test").build());
        when(statsDayWindowResolver.resolveByDate(day, "icu")).thenReturn(dayWindow);
        when(patientService.validateTimeRange(patient, startUtc, endUtc.minusNanos(1)))
            .thenReturn(StatusCode.OK);
        when(metadata.loadBalanceGroups(query, query.readRange())).thenReturn(groups);
        when(balances.calculateForDisplay(query, groups)).thenReturn(stats);
        when(params.getMonitoringParams("icu")).thenReturn(dictionary);
        when(mapper.toGroupRecords(stats, dictionary)).thenReturn(values);
        when(renderer.generateBalanceReport("report.pdf", dayWindow, patient, layout, values))
            .thenReturn(rendered);
        String medicationKey = LockKeys.medicationOrderGroup(42L);
        String monitoringKey = LockKeys.patientMonitoringRecord(42L);
        String reportKey = LockKeys.patientNursingReport(42L);
        prepareTransaction(medicationKey, monitoringKey, reportKey);

        MonitoringReportResult result = createGenerator().generate(request);

        assertThat(result).isSameAs(rendered);
        InOrder order = inOrder(statsDayWindowResolver, patientService, metadata, balances, params,
            mapper, transactionManager, jdbcTemplate, renderer);
        order.verify(statsDayWindowResolver).resolveByDate(day, "icu");
        order.verify(patientService).validateTimeRange(patient, startUtc, endUtc.minusNanos(1));
        order.verify(metadata).loadBalanceGroups(query, query.readRange());
        order.verify(transactionManager).getTransaction(any());
        order.verify(jdbcTemplate).queryForObject(anyString(), eq(String.class), eq(medicationKey));
        order.verify(jdbcTemplate).queryForObject(anyString(), eq(String.class), eq(monitoringKey));
        order.verify(jdbcTemplate).queryForObject(anyString(), eq(String.class), eq(reportKey));
        order.verify(balances).calculateForDisplay(query, groups);
        order.verify(params).getMonitoringParams("icu");
        order.verify(mapper).toGroupRecords(stats, dictionary);
        order.verify(renderer).generateBalanceReport("report.pdf", dayWindow, patient,
            layout, values);
        order.verify(transactionManager).commit(transaction);
        verifyNoMoreInteractions(metadata, balances);
        verifyNoInteractions(settings, observations);
    }

    @Test
    void rejectsBalanceReportWhenAdmissionFallsExactlyAtTheStatisticsDayEnd() {
        MonitoringReportRequest request = balanceReport();
        PatientRecord patient = request.getPatientRecord();
        patient.setAdmissionTime(endUtc);
        when(statsDayWindowResolver.resolveByDate(day, "icu")).thenReturn(dayWindow);
        when(patientService.validateTimeRange(patient, startUtc, endUtc.minusNanos(1)))
            .thenReturn(StatusCode.SHIFT_START_BEFORE_ADMISSION);

        assertRejected(request, StatusCode.SHIFT_START_BEFORE_ADMISSION);
    }

    @Test
    void rollsBackAndSkipsRenderingWhenObservationReadFails() {
        when(settings.getDeptMonitoringSettings("icu"))
            .thenReturn(DeptMonitoringSettingsPB.getDefaultInstance());
        IllegalStateException failure = new IllegalStateException("读取观察项失败");
        when(observations.readGroups(42L,
            new RecordTimeRange(observationStart, observationStart.plusHours(4)), List.of()))
            .thenThrow(failure);
        prepareTransaction(LockKeys.patientMonitoringRecord(42L));

        assertThatThrownBy(() -> createGenerator().generate(observationReport()))
            .isSameAs(failure);
        verify(transactionManager).rollback(transaction);
        verifyNoInteractions(renderer);
    }

    @Test
    void passesThroughTheRendererErrorAndCompletesTheReadTransaction() {
        MonitoringReportRequest request = observationReport();
        when(settings.getDeptMonitoringSettings("icu"))
            .thenReturn(DeptMonitoringSettingsPB.getDefaultInstance());
        MonitoringReportResult error = new MonitoringReportResult(ReturnCode.newBuilder()
            .setCode(StatusCode.FAILED_TO_GENERATE_PDF_REPORT_VALUE).build(), 0);
        when(renderer.generateMonitoringReport("report.pdf", observationStart,
            request.getPatientRecord(), List.of(), List.of())).thenReturn(error);
        prepareTransaction(LockKeys.patientMonitoringRecord(42L));

        assertThat(createGenerator().generate(request)).isSameAs(error);
        verify(transactionManager).commit(transaction);
    }

    @Test
    void rejectsMissingAccountOrInconsistentPatientBeforeGroupInitialization() {
        MonitoringReportRequest request = observationReport();
        request.setAccountId(null);
        assertRejected(request, StatusCode.ACCOUNT_NOT_FOUND);
        request.setAccountId("admin");
        request.setDeptId("other");
        assertRejected(request, StatusCode.PATIENT_DEPT_MISMATCH);
        request.setPid(43L);
        assertRejected(request, StatusCode.PATIENT_NOT_FOUND);
        request.setPatientRecord(null);
        assertRejected(request, StatusCode.PATIENT_NOT_FOUND);
    }

    @Test
    void validatesOriginalRangeAndGroupTypeBeforeResolvingStatisticsDay() {
        for (MonitoringReportRequest request : List.of(observationReport(), balanceReport())) {
            request.setBalanceReport(!request.isBalanceReport());
            assertRejected(request, StatusCode.INVALID_PARAM_VALUE);
            request.setBalanceReport(!request.isBalanceReport());
            request.setQueryEndUtc(request.getQueryStartUtc());
            assertRejected(request, StatusCode.INVALID_TIME_RANGE);
            request.setQueryStartUtc(null);
            assertRejected(request, StatusCode.INVALID_TIME_FORMAT);
        }
        verifyNoInteractions(statsDayWindowResolver, patientService);
    }

    private void assertRejected(MonitoringReportRequest request, StatusCode status) {
        MonitoringReportResult result = createGenerator().generate(request);
        assertThat(result.getReturnCode().getCode()).isEqualTo(status.getNumber());
        assertThat(result.getRotationDegree()).isZero();
        verifyNoInteractions(metadata, observations, balances, renderer, transactionManager,
            jdbcTemplate);
    }

    private MonitoringReportRequest observationReport() {
        PatientRecord patient = new PatientRecord();
        patient.setId(42L);
        patient.setDeptId("icu");
        return MonitoringReportRequest.builder()
            .pid(42L).deptId("icu").groupType(MonEnums.GROUP_TYPE_MONITORING)
            .queryStartUtc(observationStart).queryEndUtc(observationStart.plusHours(4))
            .reportPath("report.pdf").patientRecord(patient).accountId("admin")
            .shiftStartTime(observationStart).balanceReport(false).build();
    }

    private MonitoringReportRequest balanceReport() {
        MonitoringReportRequest request = observationReport();
        request.setBalanceReport(true);
        request.setGroupType(MonEnums.GROUP_TYPE_BALANCE);
        request.setQueryStartUtc(midnightUtc.plusHours(5));
        request.setQueryEndUtc(midnightUtc.plusHours(29));
        request.setShiftStartTime(day.minusDays(1).atTime(8, 0));
        return request;
    }

    private void prepareTransaction(String... keys) {
        when(transactionManager.getTransaction(any())).thenReturn(transaction);
        for (String key : keys) {
            when(jdbcTemplate.queryForObject(anyString(), eq(String.class), eq(key)))
                .thenReturn(key);
        }
    }

    private StandardMonitoringReportGenerator createGenerator() {
        Config.Builder config = Config.newBuilder().setZoneId("Asia/Shanghai");
        for (int i = 0; i < StatusCode.LAST_CODE_VALUE; ++i) {
            config.getTextBuilder().addStatusCodeMsg("");
        }
        return new StandardMonitoringReportGenerator(config.build(), metadata, params,
            observations, settings, balances, mapper, renderer, statsDayWindowResolver,
            patientService, new LockExecutor(transactionManager, jdbcTemplate));
    }

    private final LocalDateTime observationStart =
        LocalDateTime.of(2025, 9, 18, 8, 0, 12, 345678901);
    private final LocalDate day = LocalDate.of(2025, 9, 18);
    private final LocalDateTime midnightUtc = day.minusDays(1).atTime(16, 0);
    private final LocalDateTime startUtc = midnightUtc.plusHours(6);
    private final LocalDateTime endUtc = startUtc.plusDays(1);
    private final StatsDayWindow dayWindow = new StatsDayWindow(midnightUtc,
        midnightUtc.plusHours(8), midnightUtc.plusDays(1).plusHours(8), startUtc, endUtc, 6, 8, 12);
    private final List<MonitoringGroupBetaPB> layout =
        List.of(MonitoringGroupBetaPB.newBuilder().setId(20).build());
    private final List<MonitoringGroupRecordsPB> values =
        List.of(MonitoringGroupRecordsPB.newBuilder().setDeptMonitoringGroupId(20).build());
    private final PatientMonMetaService metadata = mock(PatientMonMetaService.class);
    private final DeptMonMetaReader params = mock(DeptMonMetaReader.class);
    private final ObservationRecordReader observations = mock(ObservationRecordReader.class);
    private final SettingService settings = mock(SettingService.class);
    private final BalanceStatsService balances = mock(BalanceStatsService.class);
    private final BalanceRecordMapper mapper = mock(BalanceRecordMapper.class);
    private final MonitoringReportService renderer = mock(MonitoringReportService.class);
    private final StatsDayWindowResolver statsDayWindowResolver =
        mock(StatsDayWindowResolver.class);
    private final PatientService patientService = mock(PatientService.class);
    private final PlatformTransactionManager transactionManager =
        mock(PlatformTransactionManager.class);
    private final TransactionStatus transaction = new SimpleTransactionStatus();
    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final MonitoringReportResult rendered = new MonitoringReportResult(
        ReturnCode.newBuilder().setCode(StatusCode.OK_VALUE).build(), 90);
}
