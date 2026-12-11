package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import static com.jingyicare.jingyi_icis_engine.testutils.StatsDayTestUtils.newStatsDayWindowResolver;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.test.util.ReflectionTestUtils;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkFieldDataPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringCodeRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringRecordValPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.BalanceCalculator;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataSourceIds;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayConfigReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

public class PatientBalanceRecordsDataSourceHandlerTests {
    @Test
    public void handleBuildsRowsFromBalanceCalculatorAndMatchesStrictHours() {
        TestContext ctx = new TestContext("Asia/Shanghai");
        LocalDateTime balanceStart = LocalDateTime.of(2026, 4, 15, 22, 0);
        LocalDateTime balanceEnd = balanceStart.plusDays(1);
        LocalDateTime cutoff = LocalDateTime.of(2026, 4, 16, 16, 0);
        // 次日零点及其后的配置均不属于本统计日；旧 UTC +24h 截止会误选 10 点配置。
        when(ctx.statsDayConfigReader.listActiveByDept("patient-dept"))
            .thenReturn(List.of(
                BalanceStatsShift.builder().startHour(10).monStartHour(7)
                    .effectiveTime(cutoff.plusHours(2)).build(),
                BalanceStatsShift.builder().startHour(9).monStartHour(7)
                    .effectiveTime(cutoff).build(),
                BalanceStatsShift.builder().startHour(6).monStartHour(7)
                    .effectiveTime(LocalDateTime.of(2026, 4, 1, 0, 0)).build()));
        ctx.withParams();
        List<MonitoringCodeRecordsPB> displayRecords = List.of(
            codeRecords("intravenous_intake",
                recordVal("90", balanceStart),
                recordVal("100", balanceStart),
                recordVal("ignored", balanceStart.plusMinutes(30)),
                recordVal("999", balanceStart.minusHours(1)),
                recordVal("999", balanceEnd),
                recordVal("150", null)),
            codeRecords("intravenous_intake", recordVal("999", balanceStart)),
            codeRecords("hourly_intake",
                recordVal("100", balanceStart),
                recordVal("50", balanceStart.plusHours(1)),
                recordVal("150", null)),
            codeRecords("total_intake",
                recordVal("100", balanceStart),
                recordVal("150", balanceStart.plusHours(1)),
                recordVal("150", null))
        );
        var recordsResult = ctx.withBalanceRecords(displayRecords);
        recordsResult.recordsQueryStartUtc = balanceStart.minusDays(1);
        recordsResult.recordsQueryEndUtc = balanceEnd.plusDays(1);
        recordsResult.balanceStatTimeUtcHistory = List.of(balanceStart.minusDays(1), balanceStart);
        List<PatientMonitoringRecord> fullRecords = List.of(balanceStart.minusSeconds(1),
            balanceStart.plusHours(1), balanceStart, balanceEnd).stream()
            .map(time -> PatientMonitoringRecord.builder().effectiveTime(time).build()).toList();
        recordsResult.recordList = fullRecords;
        doAnswer(invocation -> {
            BalanceCalculator.GetGroupRecordsListArgs args = invocation.getArgument(0);
            assertThat(args.startTime).isEqualTo(recordsResult.recordsQueryStartUtc);
            assertThat(args.endTime).isEqualTo(recordsResult.recordsQueryEndUtc);
            assertThat(args.balanceStatTimeUtcHistory).containsExactlyElementsOf(recordsResult
                .balanceStatTimeUtcHistory);
            assertThat(args.recordList).containsExactlyElementsOf(fullRecords);
            return null;
        }).when(ctx.balanceCalculator).storeGroupRecordsStats(any());
        when(ctx.balanceCalculator.getGroupRecordsList(any())).thenAnswer(invocation -> {
            BalanceCalculator.GetGroupRecordsListArgs args = invocation.getArgument(0);
            assertThat(args.startTime).isEqualTo(balanceStart);
            assertThat(args.endTime).isEqualTo(balanceEnd);
            assertThat(args.recordList).containsExactly(fullRecords.get(1), fullRecords.get(2));
            return List.of(MonitoringGroupRecordsPB.newBuilder()
                .setDeptMonitoringGroupId(1).addAllCodeRecords(displayRecords).build());
        });

        JfkDataSourcePB request = input(List.of("intravenous_intake", "missing", "hourly_intake",
            "total_intake"));
        Pair<ReturnCode, JfkDataSourcePB> result = ctx.handler().handle(request);

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK.ordinal());
        Map<String, List<List<String>>> output = toOutputMap(result.getSecond());
        assertThat(output.get("param_name")).containsExactly(List.of("静脉入量"), List.of("每小时入量"), List.of("累计入量"));
        assertThat(output.get("acc_ml")).containsExactly(List.of("150"), List.of("150"), List.of("150"));
        assertThat(output.get("hour1")).containsExactly(List.of("100"), List.of("100"), List.of("100"));
        assertThat(output.get("hour2")).containsExactly(List.of(""), List.of("50"), List.of("150"));
        assertThat(output.get("hour24")).hasSize(3);

        verify(ctx.patientDrainageReader).listParamCodes(
            10001L, balanceStart, balanceStart.plusHours(24));
        verify(ctx.patientMonitoringService).getMonitoringRecordsWithMedicationLock(
            eq(10001L), eq("patient-dept"), eq(1), eq(balanceStart), eq(balanceStart.plusHours(24)),
            eq(false), eq(List.of()), eq("42")
        );
        verify(ctx.balanceCalculator).storeGroupRecordsStats(any(BalanceCalculator.GetGroupRecordsListArgs.class));
        InOrder order = inOrder(ctx.patientMonMetaService, ctx.lockExecutor,
            ctx.patientMonitoringService, ctx.balanceCalculator);
        order.verify(ctx.patientMonMetaService).listPatientMonitoringGroups(
            10001L, "patient-dept", 1, List.of(), "42");
        order.verify(ctx.lockExecutor).execute(
            eq(List.of(LockKeys.medicationOrderGroup(10001L),
                LockKeys.patientMonitoringRecord(10001L),
                LockKeys.patientNursingReport(10001L))), any());
        order.verify(ctx.patientMonitoringService).getMonitoringRecordsWithMedicationLock(
            10001L, "patient-dept", 1, balanceStart, balanceEnd, false, List.of(), "42");
        order.verify(ctx.balanceCalculator).storeGroupRecordsStats(any());
        order.verify(ctx.balanceCalculator).getGroupRecordsList(any());
        var title = new BalanceTimeRangeDataSourceHandler(ctx.support).handle(request);
        assertThat(title.getFirst().getCode()).isEqualTo(StatusCode.OK.ordinal());
        Map<String, String> labels = title.getSecond().getOutputDataList().stream()
            .collect(Collectors.toMap(JfkFieldDataPB::getId, field -> field.getVals(0).getStrVal(
                )));
        assertThat(labels).containsEntry("hour1", "6:00").containsEntry("hour24", "5:00");
        verify(ctx.statsDayConfigReader, times(2)).listActiveByDept("patient-dept");
        verifyNoMoreInteractions(ctx.statsDayConfigReader);
    }

    @Test
    void handleWithPatientMonitoringGroupLockUsesTheBatchLayout() {
        TestContext ctx = new TestContext();
        ctx.withShift(7);
        ctx.withParams();
        ctx.withBalanceRecords(List.of());
        JfkDataSourcePB request = input(List.of("intravenous_intake"));
        PatientBalanceRecordsDataSourceHandler handler = ctx.handler();

        assertThat(handler.monitoringGroupPatientId(request)).isEqualTo(10001L);
        assertThat(handler.transactionLockKeys(request))
            .containsExactly(LockKeys.medicationOrderGroup(10001L),
                LockKeys.patientMonitoringRecord(10001L),
                LockKeys.patientNursingReport(10001L));
        Pair<ReturnCode, JfkDataSourcePB> result =
            handler.handleWithPatientMonitoringGroupLock(request);

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK.ordinal());
        verify(ctx.patientMonMetaService).listPatientMonitoringGroupsWithLock(
            10001L, "patient-dept", MonEnums.GROUP_TYPE_BALANCE, List.of(), "42");
        verifyNoMoreInteractions(ctx.patientMonMetaService);
        verifyNoInteractions(ctx.lockExecutor);
        verify(ctx.balanceCalculator).storeGroupRecordsStats(any());
    }

    @Test
    public void handleRendersConfiguredRowsWithBlankValuesWhenNoRecordsExist() {
        TestContext ctx = new TestContext();
        ctx.withShift(7);
        ctx.withParams();
        ctx.withBalanceRecords(List.of());

        Pair<ReturnCode, JfkDataSourcePB> result = ctx.handler().handle(input(
            List.of("intravenous_intake", "hourly_intake", "total_intake")));

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK.ordinal());
        Map<String, List<List<String>>> output = toOutputMap(result.getSecond());
        assertThat(output.get("param_name")).containsExactly(List.of("静脉入量"), List.of("每小时入量"), List.of("累计入量"));
        assertThat(output.get("acc_ml")).containsExactly(List.of(""), List.of(""), List.of(""));
        assertThat(output.get("hour1")).containsExactly(List.of(""), List.of(""), List.of(""));
    }

    @Test
    public void handleExpandsDrainageTubePlaceholderInPlace() {
        TestContext ctx = new TestContext();
        LocalDateTime balanceStart = LocalDateTime.of(2026, 4, 16, 7, 0);
        List<String> tubeParamCodes = List.of("drain_tube_a", "drain_tube_b");
        ctx.withShift(7);
        ctx.withParams();
        when(ctx.patientDrainageReader.listParamCodes(
            10001L, balanceStart, balanceStart.plusHours(24)))
            .thenReturn(tubeParamCodes);
        ctx.withBalanceRecords(List.of(
            codeRecords("urine_output", recordVal("10", balanceStart), recordVal("20", null)),
            codeRecords("drain_tube_a", recordVal("5", balanceStart), recordVal("5", null)),
            codeRecords("drain_tube_b", recordVal("8", balanceStart), recordVal("8", null)),
            codeRecords("hourly_output", recordVal("23", balanceStart), recordVal("23", null))
        ));

        Pair<ReturnCode, JfkDataSourcePB> result = ctx.handler().handle(input(
            List.of("urine_output", "compactreportdrainagetubeparams", "hourly_output")));

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK.ordinal());
        Map<String, List<List<String>>> output = toOutputMap(result.getSecond());
        assertThat(output.get("param_name")).containsExactly(
            List.of("尿量"), List.of("腹腔引流"), List.of("胸腔引流"), List.of("每小时出量"));
        assertThat(output.get("acc_ml")).containsExactly(List.of("20"), List.of("5"), List.of("8"), List.of("23"));
        assertThat(output.get("hour1")).containsExactly(List.of("10"), List.of("5"), List.of("8"), List.of("23"));

        verify(ctx.patientMonMetaService).listPatientMonitoringGroups(
            eq(10001L), eq("patient-dept"), eq(1), eq(tubeParamCodes), eq("42"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {-1, 24})
    public void handleReturnsErrorWhenStartHourIsInvalid(Integer startHour) {
        TestContext ctx = new TestContext();
        ctx.withShift(startHour);

        JfkDataSourcePB request = input(List.of("intravenous_intake"));
        for (var result : List.of(ctx.handler().handle(request),
                new BalanceTimeRangeDataSourceHandler(ctx.support).handle(request))) {
            assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE
                .ordinal());
            assertThat(result.getSecond()).isNull();
        }
        verifyNoInteractions(ctx.patientMonitoringService, ctx.balanceCalculator);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {0})
    public void handleUsesDefaultOrConfiguredMidnightWindow(Integer configuredHour) {
        TestContext ctx = new TestContext();
        if (configuredHour != null) ctx.withShift(configuredHour);
        ctx.withParams();
        LocalDateTime start = LocalDateTime.of(2026, 4, 16,
            configuredHour == null ? 8 : configuredHour, 0);
        var recordsResult = ctx.withBalanceRecords(List.of(
            codeRecords("intravenous_intake", recordVal("12", start))));
        recordsResult.recordsQueryStartUtc = start;
        recordsResult.recordsQueryEndUtc = start.plusDays(1);
        recordsResult.balanceStatTimeUtcHistory = List.of(start);

        Pair<ReturnCode, JfkDataSourcePB> result = ctx.handler().handle(input(
            List.of("intravenous_intake")));

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(toOutputMap(result.getSecond()).get("hour1")).containsExactly(List.of("12"));
        verify(ctx.patientMonitoringService).getMonitoringRecordsWithMedicationLock(
            eq(10001L), eq("patient-dept"),
            eq(1),
            eq(start), eq(start.plusDays(1)), eq(false), eq(List.of()), eq("42"));
    }

    @ParameterizedTest
    @EnumSource(value = StatusCode.class, names = {"PATIENT_NOT_FOUND", "DEPT_NOT_FOUND"})
    public void handlePatientErrorsWithoutFallingBackToRequestDept(StatusCode expected) {
        TestContext ctx = new TestContext();
        when(ctx.support.getPatientReader().findById(10001L))
            .thenReturn(expected == StatusCode.PATIENT_NOT_FOUND
                ? Optional.empty() : Optional.of(new PatientRecord()));
        JfkDataSourcePB request = input(List.of("intravenous_intake"));
        for (var result : List.of(ctx.handler().handle(request),
                new BalanceTimeRangeDataSourceHandler(ctx.support).handle(request))) {
            assertThat(result.getFirst().getCode()).isEqualTo(expected.ordinal());
            assertThat(result.getSecond()).isNull();
        }
        verifyNoInteractions(ctx.statsDayConfigReader, ctx.patientMonitoringService, ctx
            .balanceCalculator);
    }

    @Test
    public void handlePreservesAccountAndSourceErrors() {
        TestContext ctx = new TestContext();
        when(ctx.userQuery.getCurrentAccount()).thenReturn(null);
        var accountError = ctx.handler().handle(input(List.of("intravenous_intake")));
        assertThat(accountError.getFirst().getCode()).isEqualTo(StatusCode.ACCOUNT_NOT_FOUND
            .ordinal());
        assertThat(accountError.getSecond()).isNull();
        verifyNoInteractions(ctx.patientMonMetaService, ctx.lockExecutor,
            ctx.patientMonitoringService);

        when(ctx.userQuery.getCurrentAccount())
            .thenReturn(new CurrentAccount("nurse", "42", "护士"));
        ctx.withParams();
        ctx.withBalanceRecords(List.of()).statusCode = StatusCode.INVALID_TIME_FORMAT;
        var sourceError = ctx.handler().handle(input(List.of("intravenous_intake")));
        assertThat(sourceError.getFirst().getCode()).isEqualTo(StatusCode.INVALID_TIME_FORMAT
            .ordinal());
        assertThat(sourceError.getSecond()).isNull();
        verifyNoInteractions(ctx.balanceCalculator);
    }

    private static JfkDataSourcePB input(List<String> paramCodes) {
        return JfkDataSourcePB.newBuilder()
            .setId(JfkDataSourceIds.compactTableScoped(JfkDataSourceIds.PATIENT_BALANCE_RECORDS, "table-228"))
            .setMetaId(JfkDataSourceIds.PATIENT_BALANCE_RECORDS)
            .addInputData(int64Input("pid", 10001L))
            .addInputData(strInput("dept_id", "request-dept"))
            .addInputData(strInput("query_start", "2026-04-16T00:00Z"))
            .addInputData(strInput("table_id", "table-228"))
            .addInputData(strArrayInput("balance_param_codes", paramCodes))
            .addInputData(doubleArrayInput("col_widths", testColWidths()))
            .addInputData(doubleInput("font_size", 8d))
            .addInputData(doubleInput("char_spacing", 0d))
            .addInputData(doubleInput("h_padding", 2d))
            .build();
    }

    private static MonitoringCodeRecordsPB codeRecords(String code, MonitoringRecordValPB... vals) {
        return MonitoringCodeRecordsPB.newBuilder()
            .setParamCode(code)
            .addAllRecordValue(List.of(vals))
            .build();
    }

    private static MonitoringRecordValPB recordVal(String value, LocalDateTime recordedAtUtc) {
        return MonitoringRecordValPB.newBuilder()
            .setId(recordedAtUtc == null ? -1L : 1L)
            .setValue(GenericValuePB.newBuilder().setFloatVal(Float.parseFloat(value.equals("ignored") ? "0" : value)).build())
            .setValueStr(value)
            .setRecordedAtIso8601(TimeUtils.toIso8601String(recordedAtUtc, "UTC"))
            .build();
    }

    private static MonitoringParamPB param(String code, String name, int balanceType) {
        return MonitoringParamPB.newBuilder()
            .setCode(code)
            .setName(name)
            .setBalanceType(balanceType)
            .setValueMeta(ValueMetaPB.newBuilder()
                .setValueType(TypeEnumPB.FLOAT)
                .setDecimalPlaces(1)
                .setUnit("ml")
                .build())
            .build();
    }

    private static JfkFieldDataPB strInput(String id, String value) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .setVal(JfkValPB.newBuilder().setStrVal(value).build())
            .build();
    }

    private static JfkFieldDataPB int64Input(String id, long value) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .setVal(JfkValPB.newBuilder().setInt64Val(value).build())
            .build();
    }

    private static JfkFieldDataPB doubleInput(String id, double value) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .setVal(JfkValPB.newBuilder().setDoubleVal(value).build())
            .build();
    }

    private static JfkFieldDataPB strArrayInput(String id, List<String> values) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .addAllVals(values.stream()
                .map(value -> JfkValPB.newBuilder().setStrVal(value).build())
                .toList())
            .build();
    }

    private static JfkFieldDataPB doubleArrayInput(String id, List<Double> values) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .addAllVals(values.stream()
                .map(value -> JfkValPB.newBuilder().setDoubleVal(value).build())
                .toList())
            .build();
    }

    private static List<Double> testColWidths() {
        List<Double> widths = new java.util.ArrayList<>(Collections.nCopies(26, 40d));
        widths.set(0, 80d);
        return widths;
    }

    private static Map<String, List<List<String>>> toOutputMap(JfkDataSourcePB output) {
        return output.getOutputDataList().stream()
            .collect(Collectors.toMap(
                JfkFieldDataPB::getId,
                field -> field.getValsList().stream()
                    .map(val -> List.copyOf(val.getStrsValList()))
                    .toList()
            ));
    }

    private static class TestContext {
        private final JfkDataSourceSupport support;
        private final StatsDayConfigReader statsDayConfigReader = mock(StatsDayConfigReader.class);
        private final PatientMonMetaService patientMonMetaService =
            mock(PatientMonMetaService.class);
        private final DeptMonMetaReader deptMonMetaReader = mock(DeptMonMetaReader.class);
        private final PatientMonitoringService patientMonitoringService = mock(PatientMonitoringService.class);
        private final BalanceCalculator balanceCalculator = mock(BalanceCalculator.class);
        private final PatientDrainageReader patientDrainageReader =
            mock(PatientDrainageReader.class);
        private final UserQuery userQuery = mock(UserQuery.class);
        private final LockExecutor lockExecutor = mock(LockExecutor.class);

        private TestContext() {
            this("UTC");
        }

        private TestContext(String zoneId) {
            this.support = mockSupport(zoneId);
            when(lockExecutor.execute(any(), any()))
                .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
            ReflectionTestUtils.setField(support, "statisticsDayWindowResolver",
                newStatsDayWindowResolver(statsDayConfigReader, zoneId));
            when(userQuery.getCurrentAccount())
                .thenReturn(new CurrentAccount("nurse", "42", "护士"));
            when(patientDrainageReader.listParamCodes(any(), any(), any())).thenReturn(List.of());
            when(patientMonMetaService.listPatientMonitoringGroups(
                any(), any(), anyInt(), any(), any())).thenReturn(List.of());
        }

        private PatientBalanceRecordsDataSourceHandler handler() {
            return new PatientBalanceRecordsDataSourceHandler(
                support,
                patientMonMetaService,
                deptMonMetaReader,
                patientMonitoringService,
                balanceCalculator,
                patientDrainageReader,
                userQuery,
                new ReportProperties(),
                new DefaultResourceLoader(),
                lockExecutor
            );
        }

        private void withShift(Integer startHour) {
            when(statsDayConfigReader.listActiveByDept("patient-dept"))
                .thenReturn(List.of(BalanceStatsShift.builder()
                    .id(1L)
                    .deptId("patient-dept")
                    .startHour(startHour)
                    .monStartHour(7)
                    .effectiveTime(LocalDateTime.of(2026, 4, 1, 0, 0))
                    .isDeleted(false)
                    .build()));
        }

        private void withParams() {
            when(deptMonMetaReader.getMonitoringParams("patient-dept")).thenReturn(Map.of(
                "intravenous_intake", param("intravenous_intake", "静脉入量", 1),
                "hourly_intake", param("hourly_intake", "每小时入量", 3),
                "total_intake", param("total_intake", "累计入量", 0),
                "urine_output", param("urine_output", "尿量", 2),
                "drain_tube_a", param("drain_tube_a", "腹腔引流", 2),
                "drain_tube_b", param("drain_tube_b", "胸腔引流", 2),
                "hourly_output", param("hourly_output", "每小时出量", 3),
                "total_output", param("total_output", "累计出量", 0)
            ));
        }

        private PatientMonitoringService.GetMonitoringRecordsResult withBalanceRecords(
            List<MonitoringCodeRecordsPB> codeRecords) {
            PatientMonitoringService.GetMonitoringRecordsResult recordsResult =
                new PatientMonitoringService.GetMonitoringRecordsResult();
            recordsResult.recordsQueryStartUtc = LocalDateTime.of(2026, 4, 16, 7, 0);
            recordsResult.recordsQueryEndUtc = LocalDateTime.of(2026, 4, 17, 7, 0);
            recordsResult.balanceStatTimeUtcHistory = List.of(LocalDateTime.of(2026, 4, 16, 7, 0));
            recordsResult.groupBetaList = List.of();
            recordsResult.recordList = List.of();
            when(patientMonitoringService.getMonitoringRecordsWithMedicationLock(
                any(), any(), anyInt(), any(), any(), any(Boolean.class), any(), any()))
                .thenReturn(recordsResult);
            when(balanceCalculator.getGroupRecordsList(any(BalanceCalculator.GetGroupRecordsListArgs.class)))
                .thenReturn(List.of(MonitoringGroupRecordsPB.newBuilder()
                    .setDeptMonitoringGroupId(1)
                    .addAllCodeRecords(codeRecords)
                    .build()));
            return recordsResult;
        }

        private static JfkDataSourceSupport mockSupport(String zoneId) {
            PatientReader patientReader = mock(PatientReader.class);
            PatientRecord patient = new PatientRecord();
            patient.setId(10001L);
            patient.setDeptId("patient-dept");
            when(patientReader.findById(10001L)).thenReturn(Optional.of(patient));

            JfkDataSourceSupport support = mock(JfkDataSourceSupport.class);
            when(support.getStatusMsgList()).thenReturn(Collections.nCopies(400, "status"));
            when(support.getZoneId()).thenReturn(zoneId);
            when(support.getPatientReader()).thenReturn(patientReader);
            doCallRealMethod().when(support).addArrayOutput(any(), any(), any());
            doCallRealMethod().when(support).resolvePatientDayContext(any(), any());
            doCallRealMethod().when(support).resolveStatisticsDayWindow(any(), any());
            when(support.newOutputBuilder(any(JfkDataSourcePB.class))).thenAnswer(invocation -> {
                JfkDataSourcePB input = invocation.getArgument(0);
                return JfkDataSourcePB.newBuilder()
                    .setId(input.getId())
                    .setMetaId(input.getMetaId())
                    .addAllInputData(input.getInputDataList());
            });
            return support;
        }
    }
}
