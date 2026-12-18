package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringCodeRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringRecordValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientService;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportResult;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class StandardMonitoringReportGeneratorTests {
    @Test
    void observesGraceAndPrefersFirstManualValueInTheSameMinute() {
        MonitoringReportRequest request = observationReport();
        when(metadata.reportGroups(42L, "icu", MonEnums.GROUP_TYPE_MONITORING, List.of()))
            .thenReturn(layout);
        when(settings.getDeptMonitoringSettings("icu")).thenReturn(
            DeptMonitoringSettingsPB.newBuilder().setHeadCustomTimePointGraceMinutes(5)
                .setTailCustomTimePointGraceMinutes(10).build());
        RecordTimeRange readRange = new RecordTimeRange(observationStart.minusMinutes(5),
            observationStart.plusHours(4).plusMinutes(10));
        when(reader.readObservations(42L, "icu", readRange)).thenReturn(List.of(
            observation(1, "dev-a", 16), observation(2, "manual", 18),
            observation(3, "manual", 20)));
        List<MonitoringGroupRecordsPB> expected = List.of(MonitoringGroupRecordsPB.newBuilder()
            .setDeptMonitoringGroupId(20).addCodeRecords(MonitoringCodeRecordsPB.newBuilder()
                .setParamCode("test").addRecordValue(MonitoringRecordValPB.newBuilder()
                    .setId(2).setValueStr("18")
                    .setValue(GenericValuePB.newBuilder().setFloatVal(18))
                    .setRecordedAtIso8601(TimeUtils.toIso8601String(
                        observationStart, "Asia/Shanghai")))).build());
        when(renderer.generateMonitoringReport(
            "report.pdf", observationStart, request.getPatientRecord(), layout, expected))
            .thenReturn(rendered);

        MonitoringReportResult result = createGenerator().generate(request);

        assertThat(result).isSameAs(rendered);
        InOrder order = inOrder(metadata, settings, reader, renderer);
        order.verify(metadata).reportGroups(42L, "icu", MonEnums.GROUP_TYPE_MONITORING, List.of());
        order.verify(settings).getDeptMonitoringSettings("icu");
        order.verify(reader).readObservations(42L, "icu", readRange);
        order.verify(renderer).generateMonitoringReport(
            "report.pdf", observationStart, request.getPatientRecord(), layout, expected);
        verifyNoMoreInteractions(metadata, reader);
        verifyNoInteractions(statsDayWindowResolver, patientService, mapper, params);
    }

    private PatientMonitoringRecord observation(long id, String source, int value) {
        MonitoringValuePB raw = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        return PatientMonitoringRecord.builder().id(id).monitoringParamCode("test")
            .source(source).effectiveTime(observationStart.plusSeconds(id))
            .paramValue(ProtoUtils.encodeMonitoringValue(raw)).paramValueStr(String.valueOf(value))
            .build();
    }

    @Test
    void usesTheSnapshotBalanceAndItsGroupsForTheSelectedLocalDay() {
        MonitoringReportRequest request = balanceReport();
        PatientRecord patient = request.getPatientRecord();
        BalanceStats stats = BalanceStatsCalculator.aggregate(BalanceCalculationInput.fromRecords(
            42L, new RecordTimeRange(startUtc, endUtc), layout, List.of()));
        Map<String, MonitoringParamPB> dictionary = Map.of("test",
            MonitoringParamPB.newBuilder().setCode("test").build());
        when(statsDayWindowResolver.resolveByDate(day, "icu")).thenReturn(dayWindow);
        when(patientService.validateTimeRange(patient, startUtc, endUtc.minusNanos(1)))
            .thenReturn(StatusCode.OK);
        when(reader.readStandard(42L, "icu", dayWindow)).thenReturn(
            new NursingReportReader.Day(List.of(), List.of(), stats, List.of()));
        when(params.getMonitoringParams("icu")).thenReturn(dictionary);
        when(mapper.toGroupRecords(stats, dictionary)).thenReturn(values);
        when(renderer.generateBalanceReport("report.pdf", dayWindow, patient, layout, values))
            .thenReturn(rendered);

        MonitoringReportResult result = createGenerator().generate(request);

        assertThat(result).isSameAs(rendered);
        InOrder order = inOrder(statsDayWindowResolver, patientService, reader, params,
            mapper, renderer);
        order.verify(statsDayWindowResolver).resolveByDate(day, "icu");
        order.verify(patientService).validateTimeRange(patient, startUtc, endUtc.minusNanos(1));
        order.verify(reader).readStandard(42L, "icu", dayWindow);
        order.verify(params).getMonitoringParams("icu");
        order.verify(mapper).toGroupRecords(stats, dictionary);
        order.verify(renderer).generateBalanceReport("report.pdf", dayWindow, patient,
            layout, values);
        verifyNoMoreInteractions(reader);
        verifyNoInteractions(settings, metadata);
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
    void skipsRenderingWhenSnapshotReadFails() {
        when(settings.getDeptMonitoringSettings("icu"))
            .thenReturn(DeptMonitoringSettingsPB.getDefaultInstance());
        IllegalStateException failure = new IllegalStateException("读取观察项失败");
        when(reader.readObservations(42L, "icu",
            new RecordTimeRange(observationStart, observationStart.plusHours(4))))
            .thenThrow(failure);

        assertThatThrownBy(() -> createGenerator().generate(observationReport()))
            .isSameAs(failure);
        verifyNoInteractions(renderer);
    }

    @Test
    void passesThroughTheRendererError() {
        MonitoringReportRequest request = observationReport();
        when(settings.getDeptMonitoringSettings("icu"))
            .thenReturn(DeptMonitoringSettingsPB.getDefaultInstance());
        MonitoringReportResult error = new MonitoringReportResult(ReturnCode.newBuilder()
            .setCode(StatusCode.FAILED_TO_GENERATE_PDF_REPORT_VALUE).build(), 0);
        when(renderer.generateMonitoringReport("report.pdf", observationStart,
            request.getPatientRecord(), List.of(), List.of())).thenReturn(error);

        assertThat(createGenerator().generate(request)).isSameAs(error);
    }

    @Test
    void rejectsMissingAccountOrInconsistentPatientBeforeReadingSnapshots() {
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
        verifyNoInteractions(metadata, reader, mapper, settings, renderer);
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

    private StandardMonitoringReportGenerator createGenerator() {
        Config.Builder config = Config.newBuilder().setZoneId("Asia/Shanghai");
        for (int i = 0; i < StatusCode.LAST_CODE_VALUE; ++i) {
            config.getTextBuilder().addStatusCodeMsg("");
        }
        return new StandardMonitoringReportGenerator(config.build(), metadata, params,
            settings, reader, mapper, renderer, statsDayWindowResolver, patientService);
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
        List.of(MonitoringGroupBetaPB.newBuilder().setId(20)
            .addParam(MonitoringParamPB.newBuilder().setCode("test")).build());
    private final List<MonitoringGroupRecordsPB> values =
        List.of(MonitoringGroupRecordsPB.newBuilder().setDeptMonitoringGroupId(20).build());
    private final PatientMonMetaService metadata = mock(PatientMonMetaService.class);
    private final DeptMonMetaReader params = mock(DeptMonMetaReader.class);
    private final SettingService settings = mock(SettingService.class);
    private final NursingReportReader reader = mock(NursingReportReader.class);
    private final BalanceRecordMapper mapper = mock(BalanceRecordMapper.class);
    private final MonitoringReportService renderer = mock(MonitoringReportService.class);
    private final StatsDayWindowResolver statsDayWindowResolver =
        mock(StatsDayWindowResolver.class);
    private final PatientService patientService = mock(PatientService.class);
    private final MonitoringReportResult rendered = new MonitoringReportResult(
        ReturnCode.newBuilder().setCode(StatusCode.OK_VALUE).build(), 90);
}
