package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.BalanceGroupSummaryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringCodeRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringRecordValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BalanceRecordMapperTests {
    @Test
    void intakeKeepsSourceValuesAndConvertsOnlyTheGroupTotals() {
        LocalDateTime later = START.plusHours(9);
        List<PatientMonitoringRecord> rows = List.of(
            row(1, "code1", START, decimal(1.23456f), "1.23"),
            row(2, "code1", later, decimal(2f), "2.0"));
        MonitoringGroupBetaPB intake = group(101, "摄入组", MonEnums.BALANCE_TYPE_IN,
            meta(TypeEnumPB.FLOAT, 4), IN);
        BalanceStats stats = aggregate(List.of(intake), rows);
        assertThat(stats.groups().getFirst().series().values()).containsExactly(
            new TimeValue(START, decimal(1.23456f)), new TimeValue(later, decimal(2)));
        MonitoringCodeRecordsPB code = mapper.toGroupRecords(stats, Map.of())
            .getFirst().getCodeRecords(0);
        assertThat(code.getParamCode()).isEqualTo("code1");
        assertThat(code.getRecordValueList()).containsExactly(
            cell(1, START, decimal(1.23456f), "1.23"),
            cell(2, later, decimal(2f), "2.0"),
            cell(VIRTUAL, null, decimal(3.23456f), "3.235"));

        MonitoringGroupBetaPB integerGroup = intake.toBuilder().setSumValueMeta(INT).build();
        BalanceStats converted = aggregate(List.of(integerGroup), rows);
        assertThat(converted.groups().getFirst().series().values()).containsExactly(
            new TimeValue(START, integer(1)), new TimeValue(later, integer(2)));
        assertThat(mapper.toGroupRecords(converted, Map.of()).getFirst().getCodeRecords(0))
            .isEqualTo(code);
    }

    @Test
    void outputRetainsRecordedTextAndRoundsOnlyTheDisplayedTotal() {
        MonitoringGroupBetaPB output = group(102, "排出组", MonEnums.BALANCE_TYPE_OUT,
            meta(TypeEnumPB.FLOAT, 4), OUT);
        BalanceStats stats = aggregate(List.of(output), List.of(
            row(1, "code3", START, decimal(1.23456f), "1.23")));
        assertThat(stats.groups().getFirst().series().values())
            .containsExactly(new TimeValue(START, decimal(1.23456f)));
        MonitoringCodeRecordsPB code = mapper.toGroupRecords(stats, Map.of())
            .getFirst().getCodeRecords(0);
        assertThat(code.getParamCode()).isEqualTo("code3");
        assertThat(code.getRecordValueList()).containsExactly(
            cell(1, START, decimal(1.23456f), "1.23"),
            cell(VIRTUAL, null, decimal(1.23456f), "1.235"));
    }

    @Test
    void observationWithoutBalanceTypeIsShownButNeverSummed() {
        MonitoringGroupBetaPB intake = group(101, "摄入组", MonEnums.BALANCE_TYPE_IN,
            meta(TypeEnumPB.FLOAT, 4), param("code1", MonEnums.BALANCE_TYPE_NAN, FLOAT));
        BalanceStats stats = aggregate(List.of(intake), List.of(
            row(1, "code1", START, decimal(1.23456f), "1.23")));
        assertThat(stats.groups().getFirst().series().values()).isEmpty();
        MonitoringCodeRecordsPB code = mapper.toGroupRecords(stats, Map.of())
            .getFirst().getCodeRecords(0);
        assertThat(code.getParamCode()).isEqualTo("code1");
        assertThat(code.getRecordValueList()).containsExactly(
            cell(1, START, decimal(1.23456f), "1.23"));
    }

    @Test
    void groupUsesConfiguredOrderAndOnlyAddsConfiguredBalanceAmounts() {
        MonitoringGroupBetaPB intake = group(101, "摄入组", MonEnums.BALANCE_TYPE_IN, GROUP,
            IN, param("code2", MonEnums.BALANCE_TYPE_IN, INT),
            param("code3", MonEnums.BALANCE_TYPE_NAN, FLOAT));
        BalanceStats stats = aggregate(List.of(intake), List.of(
            row(1, "code1", START, decimal(1.23456f), "1.23"),
            row(2, "code1", START.plusHours(2), decimal(1.1f), "1.1"),
            row(3, "code2", START, integer(10), "10"),
            row(4, "code2", START.plusHours(1), integer(20), "20"),
            row(5, "code3", START, decimal(100), "100"),
            row(6, "code4", START, decimal(1000), "1000")));

        MonitoringGroupRecordsPB group = mapper.toGroupRecords(stats, Map.of()).getFirst();
        assertThat(group.getDeptMonitoringGroupId()).isEqualTo(101);
        assertThat(group.getCodeRecordsList()).extracting(MonitoringCodeRecordsPB::getParamCode)
            .containsExactly("code1", "code2", "code3", MonEnums.PARAM_CODE_SUMMARY);
        assertThat(group.getCodeRecords(0).getRecordValueList()).containsExactly(
            cell(1, START, decimal(1.23456f), "1.23"),
            cell(2, START.plusHours(2), decimal(1.1f), "1.1"),
            cell(VIRTUAL, null, decimal(2.33456f), "2.335"));
        assertThat(group.getCodeRecords(1).getRecordValueList()).containsExactly(
            cell(3, START, integer(10), "10"),
            cell(4, START.plusHours(1), integer(20), "20"),
            cell(VIRTUAL, null, integer(30), "30"));
        assertThat(group.getCodeRecords(2).getRecordValueList()).containsExactly(
            cell(5, START, decimal(100), "100"));
        assertThat(group.getCodeRecords(3).getRecordValueList()).containsExactly(
            cell(VIRTUAL, START, decimal(11.23456f), "11.235"),
            cell(VIRTUAL, START.plusHours(1), decimal(20), "20"),
            cell(VIRTUAL, START.plusHours(2), decimal(1.1f), "1.1"),
            cell(VIRTUAL, null, decimal(32.33456f), "32.335"));
    }

    @Test
    void groupAndNetRowsShareAmountsButKeepTheirOwnPrecisionWithoutOverrides() {
        MonitoringGroupBetaPB net = GROUPS.getLast().toBuilder().clearParam()
            .addParam(param(MonEnums.NET_HOURLY_IN_CODE, MonEnums.BALANCE_TYPE_NET, GROUP))
            .addParam(param(MonEnums.NET_ACCUMULATED_IN_CODE, MonEnums.BALANCE_TYPE_NET, GROUP))
            .build();
        BalanceStats stats = aggregate(List.of(GROUPS.get(0), GROUPS.get(1), net),
            List.of(row(1, "code1", START, decimal(1.23456f), "1.23")));

        List<MonitoringGroupRecordsPB> groups = mapper.toGroupRecords(stats, Map.of());
        assertThat(groups.getFirst().getCodeRecordsList().getLast().getRecordValueList())
            .containsExactly(cell(VIRTUAL, START, decimal(1.23456f), "1.235"),
                cell(VIRTUAL, null, decimal(1.23456f), "1.235"));
        assertThat(groups.getLast().getCodeRecordsList()).hasSize(2).allSatisfy(row ->
            assertThat(row.getRecordValueList()).containsExactly(
                cell(VIRTUAL, START, decimal(1.23456f), "1.23456"),
                cell(VIRTUAL, null, decimal(1.23456f), "1.23456")));
        assertThat(mapper.toSummaries(stats, Map.of()).getFirst().getSumStr()).isEqualTo("1.235");
    }

    @Test
    void netMergesBothAndSingleSidedTimesUsingGroupPrecisionWithoutOverrides() {
        BalanceStats stats = aggregate(GROUPS, List.of(
            row(1, "code1", START, decimal(1.23456f), "1.23"),
            row(2, "code1", START.plusHours(1), decimal(1.1f), "1.1"),
            row(3, "code3", START, decimal(10), "10.0"),
            row(4, "code3", START.plusHours(2), decimal(20), "20.0")));
        MonitoringGroupRecordsPB net = mapper.toGroupRecords(stats, Map.of()).getLast();
        assertThat(net.getDeptMonitoringGroupId()).isEqualTo(103);
        assertThat(net.getCodeRecordsList()).hasSize(1);
        assertThat(net.getCodeRecords(0).getParamCode()).isEqualTo(MonEnums.NET_HOURLY_NET_CODE);
        assertThat(net.getCodeRecords(0).getRecordValueList()).containsExactly(
            cell(VIRTUAL, START, decimal(-8.76544f), "-8.76544"),
            cell(VIRTUAL, START.plusHours(1), decimal(1.1f), "1.1"),
            cell(VIRTUAL, START.plusHours(2), decimal(-20), "-20"),
            cell(VIRTUAL, null, decimal(-27.66544f), "-27.66544"));
    }

    @Test
    void renamedOutputGroupKeepsItsRoleAndSortsUnorderedRecords() {
        BalanceStats stats = aggregate(GROUPS, List.of(
            row(5, "code2", START.plusHours(1), decimal(4.4f), "4.4"),
            row(6, "code1", START.plusHours(2), decimal(2.2f), "2.2"),
            row(7, "code4", START.plusHours(2), decimal(8.8f), "8.8"),
            row(8, "code3", START.plusHours(3), decimal(6.6f), "6.6"),
            row(1, "code1", START, decimal(1.1f), "1.1"),
            row(2, "code2", START, decimal(3.3f), "3.3"),
            row(3, "code3", START, decimal(5.5f), "5.5"),
            row(4, "code4", START, decimal(7.7f), "7.7")));
        Map<String, MonitoringParamPB> params = params(GROUPS);
        List<MonitoringGroupRecordsPB> groups = mapper.toGroupRecords(stats, params);
        assertThat(groups).extracting(MonitoringGroupRecordsPB::getDeptMonitoringGroupId)
            .containsExactly(101, 102, 103);
        MonitoringGroupRecordsPB intake = groups.get(0);
        assertThat(intake.getCodeRecordsCount()).isEqualTo(3);
        assertAmounts(intake.getCodeRecords(0), "code1", 3.3f, 1.1f, 2.2f);
        assertAmounts(intake.getCodeRecords(1), "code2", 7.7f, 3.3f, 4.4f);
        assertAmounts(intake.getCodeRecords(2), MonEnums.PARAM_CODE_SUMMARY, 11f,
            4.4f, 4.4f, 2.2f);

        MonitoringGroupRecordsPB output = groups.get(1);
        assertThat(output.getCodeRecordsCount()).isEqualTo(3);
        assertAmounts(output.getCodeRecords(0), "code3", 12.1f, 5.5f, 6.6f);
        assertAmounts(output.getCodeRecords(1), "code4", 16.5f, 7.7f, 8.8f);
        assertAmounts(output.getCodeRecords(2), MonEnums.PARAM_CODE_SUMMARY, 28.6f,
            13.2f, 8.8f, 6.6f);

        MonitoringGroupRecordsPB net = groups.get(2);
        assertThat(net.getCodeRecordsCount()).isEqualTo(1);
        assertThat(net.getCodeRecords(0).getParamCode()).isEqualTo(MonEnums.NET_HOURLY_NET_CODE);
        assertThat(net.getCodeRecords(0).getRecordValueList()).hasSize(5);
        float[] amounts = {-8.8f, 4.4f, -6.6f, -6.6f, -17.6f};
        for (int i = 0; i < amounts.length; i++) {
            float actual = net.getCodeRecords(0).getRecordValue(i).getValue().getFloatVal();
            assertThat(actual).isCloseTo(amounts[i], within(0.0001f));
        }

        assertThat(mapper.toSummaries(stats, params))
            .filteredOn(summary -> summary.getBalanceRole() == MonEnums.BALANCE_TYPE_OUT)
            .singleElement().satisfies(summary -> {
                assertThat(summary.hasBalanceRole()).isTrue();
                assertThat(summary.getDeptMonitoringGroupName()).isEqualTo("排出量");
                assertThat(summary.getSumMl()).isCloseTo(28.6d, within(0.0001d));
            });
    }

    @Test
    void sameMinuteValuesStaySeparateAndNetSummaryFollowsConfiguredColumns() {
        LocalDateTime minute = START.plusHours(8).plusMinutes(30);
        List<PatientMonitoringRecord> rows = List.of(
            row(1, "code1", minute.plusSeconds(10), decimal(30), "30"),
            row(2, "code1", minute.plusSeconds(20), decimal(20), "20"),
            row(3, "code3", minute.plusSeconds(50), decimal(12), "12"));
        BalanceStats stats = aggregate(GROUPS, rows);
        assertThat(stats.groups().getFirst().series().values()).extracting(TimeValue::time)
            .containsExactly(minute.plusSeconds(10), minute.plusSeconds(20));
        Map<String, MonitoringParamPB> params = params(GROUPS);
        MonitoringGroupRecordsPB net = mapper.toGroupRecords(stats, params).getLast();
        assertThat(net.getCodeRecords(0).getRecordValueList()).containsExactly(
            cell(VIRTUAL, minute, decimal(18), "18"),
            cell(VIRTUAL, minute, decimal(20), "20"),
            cell(VIRTUAL, null, decimal(38), "38"));
        assertThat(mapper.toSummaries(stats, params))
            .extracting(BalanceGroupSummaryPB::getDeptMonitoringGroupId)
            .containsExactly(101, 102);

        MonitoringParamPB total = param(
            MonEnums.NET_ACCUMULATED_NET_CODE, MonEnums.BALANCE_TYPE_NET, GROUP);
        List<MonitoringGroupBetaPB> expanded = List.of(GROUPS.get(0), GROUPS.get(1),
            GROUPS.get(2).toBuilder().addParam(total).build());
        BalanceStats expandedStats = aggregate(expanded, rows);
        Map<String, MonitoringParamPB> expandedParams = params(expanded);
        MonitoringGroupRecordsPB expandedNet =
            mapper.toGroupRecords(expandedStats, expandedParams).getLast();
        assertThat(expandedNet.getCodeRecords(1).getParamCode()).isEqualTo(total.getCode());
        assertThat(expandedNet.getCodeRecords(1).getRecordValueList()).containsExactly(
            cell(VIRTUAL, minute, decimal(18), "18"),
            cell(VIRTUAL, minute, decimal(38), "38"),
            cell(VIRTUAL, null, decimal(38), "38"));
        List<BalanceGroupSummaryPB> summaries = mapper.toSummaries(expandedStats, expandedParams);
        assertThat(summaries).extracting(BalanceGroupSummaryPB::getDeptMonitoringGroupId)
            .containsExactly(101, 102, 103);
        assertThat(summaries.getLast().getSumMl()).isEqualTo(38);
        assertThat(summaries.getLast().getSumStr()).isEqualTo("38");
        assertThat(summaries.getLast().getParamRecordList()).isEmpty();
    }

    @Test
    void allSixNetColumnsRespectDisplayOrderAndConvertOnlyAfterAggregation() {
        List<String> codes = List.of(
            MonEnums.NET_ACCUMULATED_OUT_CODE, MonEnums.NET_HOURLY_IN_CODE,
            MonEnums.NET_HOURLY_OUT_CODE, MonEnums.NET_ACCUMULATED_IN_CODE,
            MonEnums.NET_HOURLY_NET_CODE, MonEnums.NET_ACCUMULATED_NET_CODE);
        MonitoringGroupBetaPB.Builder net = GROUPS.getLast().toBuilder().clearParam();
        for (String code : codes) net.addParam(param(code, MonEnums.BALANCE_TYPE_NET, FLOAT));
        List<MonitoringGroupBetaPB> groups = List.of(GROUPS.get(0), GROUPS.get(1), net.build());
        LocalDateTime next = START.plusHours(1);
        BalanceStats stats = aggregate(groups, List.of(
            row(1, "code1", START, decimal(1.75f), "1.75"),
            row(2, "code1", next, decimal(2.75f), "2.75"),
            row(3, "code3", START, decimal(0.5f), "0.5"),
            row(4, "code3", next, decimal(0.75f), "0.75")));

        // 科室把入量列改为整数。累计入量、净量仍按原始小数计算。
        Map<String, MonitoringParamPB> params = params(groups);
        for (String code : List.of(MonEnums.NET_HOURLY_IN_CODE, MonEnums.NET_ACCUMULATED_IN_CODE)) {
            params.put(code, param(code, MonEnums.BALANCE_TYPE_NET, INT));
        }
        MonitoringGroupRecordsPB display = mapper.toGroupRecords(stats, params).getLast();
        assertThat(display.getCodeRecordsList()).extracting(MonitoringCodeRecordsPB::getParamCode)
            .containsExactlyElementsOf(codes);
        assertAmounts(display.getCodeRecords(0), codes.get(0), 1.25f, 0.5f, 1.25f);
        assertThat(display.getCodeRecords(1).getRecordValueList()).containsExactly(
            cell(VIRTUAL, START, integer(1), "1"),
            cell(VIRTUAL, next, integer(2), "2"),
            cell(VIRTUAL, null, integer(4), "4"));
        assertAmounts(display.getCodeRecords(2), codes.get(2), 1.25f, 0.5f, 0.75f);
        assertThat(display.getCodeRecords(3).getRecordValueList()).containsExactly(
            cell(VIRTUAL, START, integer(1), "1"),
            cell(VIRTUAL, next, integer(4), "4"),
            cell(VIRTUAL, null, integer(4), "4"));
        assertAmounts(display.getCodeRecords(4), codes.get(4), 3.25f, 1.25f, 2f);
        assertAmounts(display.getCodeRecords(5), codes.get(5), 3.25f, 1.25f, 3.25f);
    }

    @Test
    void noRecordsUnrelatedRowsAndRecordedZeroKeepDifferentOutputs() {
        Map<String, MonitoringParamPB> params = params(GROUPS);
        BalanceStats empty = aggregate(GROUPS, List.of());
        assertThat(mapper.toGroupRecords(empty, params)).isEmpty();
        assertThat(mapper.toSummaries(empty, params)).isEmpty();

        // 仅有普通观察或旧合计行时，仍展示虚拟零合计。
        for (String code : List.of("other", MonEnums.NET_HOURLY_IN_CODE)) {
            BalanceStats unrelated = aggregate(GROUPS, List.of(
                row(1, code, START, decimal(50), "50")));
            List<MonitoringGroupRecordsPB> groups = mapper.toGroupRecords(unrelated, params);
            assertThat(groups).hasSize(3);
            MonitoringGroupRecordsPB intake = groups.getFirst();
            assertThat(intake.getCodeRecordsCount()).isEqualTo(1);
            assertThat(intake.getCodeRecords(0).getParamCode())
                .isEqualTo(MonEnums.PARAM_CODE_SUMMARY);
            assertThat(intake.getCodeRecords(0).getRecordValueList())
                .containsExactly(cell(VIRTUAL, null, decimal(0), "0"));
            assertThat(mapper.toSummaries(unrelated, params).getFirst().getParamRecordList())
                .isEmpty();
        }

        BalanceStats zero = aggregate(GROUPS, List.of(row(9, "code1", START, decimal(0), "0")));
        MonitoringGroupRecordsPB intake = mapper.toGroupRecords(zero, params).getFirst();
        assertThat(intake.getCodeRecordsCount()).isEqualTo(2);
        assertThat(intake.getCodeRecords(0).getRecordValueList()).containsExactly(
            cell(9, START, decimal(0), "0"),
            cell(VIRTUAL, null, decimal(0), "0"));
        assertThat(mapper.toSummaries(zero, params).getFirst().getParamRecordList())
            .singleElement().satisfies(item -> {
                assertThat(item.getParamCode()).isEqualTo("code1");
                assertThat(item.getSumMl()).isZero();
            });
    }

    @Test
    void onlyRenderingValidatesStoredRowsForDerivedColumns() {
        PatientMonitoringRecord broken = row(1, MonEnums.NET_HOURLY_NET_CODE, START,
            decimal(7), "7").toBuilder().paramValue("!!!").build();
        BalanceStats stats = aggregate(GROUPS, List.of(broken));
        assertThat(stats.groups()).allSatisfy(group ->
            assertThat(group.series().values()).isEmpty());
        assertThatThrownBy(() -> mapper.toGroupRecords(stats, Map.of()))
            .isInstanceOf(NullPointerException.class).hasMessageContaining("解码失败");
        assertThatThrownBy(() -> mapper.toSummaries(stats, Map.of()))
            .isInstanceOf(NullPointerException.class).hasMessageContaining("解码失败");

        BalanceStats unrelated = aggregate(GROUPS, List.of(
            broken.toBuilder().monitoringParamCode("other").build()));
        assertThat(mapper.toGroupRecords(unrelated, Map.of())).hasSize(3);
        assertThat(mapper.toSummaries(unrelated, Map.of())).hasSize(2);
    }

    @Test
    void onlySummariesRequireUniqueGroupIdsEvenWhenThereAreNoRecords() {
        BalanceStats stats = aggregate(List.of(GROUPS.getFirst(), GROUPS.getFirst()), List.of());
        assertThat(mapper.toGroupRecords(stats, Map.of())).isEmpty();
        assertThatThrownBy(() -> mapper.toSummaries(stats, Map.of()))
            .isInstanceOf(IllegalStateException.class);
    }

    private static void assertAmounts(
        MonitoringCodeRecordsPB row, String code, float sum, float... amounts
    ) {
        assertThat(row.getParamCode()).isEqualTo(code);
        assertThat(row.getRecordValueCount()).isEqualTo(amounts.length + 1);
        for (int i = 0; i < amounts.length; i++) {
            assertThat(row.getRecordValue(i).getValue().getFloatVal()).isEqualTo(amounts[i]);
        }
        assertThat(row.getRecordValueList().getLast().getValue().getFloatVal())
            .isCloseTo(sum, within(0.0001f));
    }

    private static BalanceStats aggregate(
        List<MonitoringGroupBetaPB> groups, List<PatientMonitoringRecord> rows
    ) {
        RecordTimeRange range = new RecordTimeRange(START, START.plusDays(1));
        return BalanceStatsCalculator.aggregate(
            BalanceCalculationInput.fromRecords(1L, range, groups, rows));
    }

    private static Map<String, MonitoringParamPB> params(List<MonitoringGroupBetaPB> groups) {
        Map<String, MonitoringParamPB> params = new HashMap<>();
        for (MonitoringGroupBetaPB group : groups) {
            for (MonitoringParamPB param : group.getParamList()) params.put(param.getCode(), param);
        }
        return params;
    }

    private static MonitoringGroupBetaPB group(
        int id, String name, int role, ValueMetaPB meta, MonitoringParamPB... params
    ) {
        return MonitoringGroupBetaPB.newBuilder().setId(id).setName(name).setBalanceRole(role)
            .setGroupType(MonEnums.GROUP_TYPE_BALANCE).setSumValueMeta(meta)
            .addAllParam(List.of(params)).build();
    }

    private static MonitoringParamPB param(String code, int type, ValueMetaPB meta) {
        return MonitoringParamPB.newBuilder().setCode(code).setName(code).setValueMeta(meta)
            .setBalanceType(type).build();
    }

    private static ValueMetaPB meta(TypeEnumPB type, int scale) {
        return ValueMetaPB.newBuilder().setValueType(type).setUnit("mL")
            .setDecimalPlaces(scale).build();
    }

    private static PatientMonitoringRecord row(
        long id, String code, LocalDateTime time, GenericValuePB value, String text
    ) {
        MonitoringValuePB recorded = MonitoringValuePB.newBuilder().setValue(value).build();
        return PatientMonitoringRecord.builder().id(id).pid(1L).deptId("icu")
            .monitoringParamCode(code).effectiveTime(time).unit("mL").source("")
            .paramValue(ProtoUtils.encodeMonitoringValue(recorded)).paramValueStr(text).build();
    }

    private static MonitoringRecordValPB cell(
        long id, LocalDateTime time, GenericValuePB value, String text
    ) {
        return MonitoringRecordValPB.newBuilder().setId(id).setValue(value).setValueStr(text)
            .setRecordedAtIso8601(TimeUtils.toIso8601String(time, "UTC")).build();
    }

    private static GenericValuePB decimal(float value) {
        return GenericValuePB.newBuilder().setFloatVal(value).build();
    }

    private static GenericValuePB integer(long value) {
        return GenericValuePB.newBuilder().setInt64Val(value).build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2024, 11, 20, 0, 0);
    private static final long VIRTUAL = Consts.VIRTUAL_RECORD_ID;
    private static final ValueMetaPB FLOAT = meta(TypeEnumPB.FLOAT, 3);
    private static final ValueMetaPB INT = meta(TypeEnumPB.INT64, 0);
    private static final ValueMetaPB GROUP = meta(TypeEnumPB.FLOAT, 5);
    private static final MonitoringParamPB IN = param("code1", MonEnums.BALANCE_TYPE_IN, FLOAT);
    private static final MonitoringParamPB OUT = param("code3", MonEnums.BALANCE_TYPE_OUT, FLOAT);
    private static final List<MonitoringGroupBetaPB> GROUPS = List.of(
        group(101, "摄入组", MonEnums.BALANCE_TYPE_IN, GROUP,
            IN, param("code2", MonEnums.BALANCE_TYPE_IN, FLOAT)),
        group(102, "排出量", MonEnums.BALANCE_TYPE_OUT, GROUP,
            OUT, param("code4", MonEnums.BALANCE_TYPE_OUT, FLOAT)),
        group(103, "净量组", MonEnums.BALANCE_TYPE_NET, GROUP,
            param(MonEnums.NET_HOURLY_NET_CODE, MonEnums.BALANCE_TYPE_NET, GROUP)));

    private final BalanceRecordMapper mapper =
        new BalanceRecordMapper(Config.newBuilder().setZoneId("UTC").build());
}
