package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats.*;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 按科室字典与分组配置输出明细或摘要。只在输出时转换展示类型和精度。 */
@Component
public class BalanceRecordMapper {
    public BalanceRecordMapper(Config config) {
        this.zoneId = config.getZoneId();
    }

    public List<MonitoringGroupRecordsPB> toGroupRecords(
        BalanceStats stats, Map<String, MonitoringParamPB> params
    ) {
        validateDisplayRows(stats.input());
        if (!hasBalanceRecords(stats)) return List.of();
        List<MonitoringGroupRecordsPB> result = new ArrayList<>();
        for (int role : DISPLAY_ROLES) {
            Group group = stats.lastGroup(role);
            if (group != null) result.add(groupRecords(group));
        }

        Map<String, TimeSeries> byCode = BalanceStatsCalculator.netAndCumulative(stats);
        if (!byCode.isEmpty()) {
            MonitoringGroupRecordsPB.Builder net = MonitoringGroupRecordsPB.newBuilder()
                .setDeptMonitoringGroupId(stats.netGroup().getId());
            for (MonitoringParamPB param : stats.netGroup().getParamList()) {
                String code = param.getCode();
                TimeSeries series = byCode.get(code);
                if (series == null) continue;
                ValueMetaPB target = displayMeta(params, code, series.meta());
                net.addCodeRecords(seriesRow(code, series, target));
            }
            result.add(net.build());
        }
        return result;
    }

    private MonitoringGroupRecordsPB groupRecords(Group group) {
        MonitoringGroupRecordsPB.Builder result = MonitoringGroupRecordsPB.newBuilder()
            .setDeptMonitoringGroupId(group.meta().getId());
        for (Item item : group.items()) {
            MonitoringCodeRecordsPB.Builder row = MonitoringCodeRecordsPB.newBuilder()
                .setParamCode(item.param().getCode());
            for (MonitoringRecordFact record : item.records()) {
                row.addRecordValue(MonMapper.toMonitoringRecordValPB(record, zoneId));
            }
            if (item.total() != null) {
                row.addRecordValue(virtual(null, item.total(), item.param().getValueMeta()));
            }
            result.addCodeRecords(row);
        }
        TimeSeries series = group.series();
        if (series.total() != null) {
            result.addCodeRecords(seriesRow(MonEnums.PARAM_CODE_SUMMARY, series, series.meta()));
        }
        return result.build();
    }

    private MonitoringCodeRecordsPB seriesRow(
        String code, TimeSeries series, ValueMetaPB target
    ) {
        MonitoringCodeRecordsPB.Builder row = MonitoringCodeRecordsPB.newBuilder()
            .setParamCode(code);
        for (TimeValue entry : series.values()) {
            GenericValuePB value = convert(entry.value(), series.meta(), target);
            row.addRecordValue(virtual(entry.time(), value, target));
        }
        if (series.total() != null) {
            GenericValuePB total = convert(series.total(), series.meta(), target);
            row.addRecordValue(virtual(null, total, target));
        }
        return row.build();
    }

    private MonitoringRecordValPB virtual(
        LocalDateTime time, GenericValuePB value, ValueMetaPB meta
    ) {
        return MonitoringRecordValPB.newBuilder().setId(Consts.VIRTUAL_RECORD_ID)
            .setValue(value).setValueStr(ValueMetaUtils.extractAndFormatParamValue(value, meta))
            .setRecordedAtIso8601(TimeUtils.toIso8601String(time, zoneId)).build();
    }

    public List<BalanceGroupSummaryPB> toSummaries(
        BalanceStats stats, Map<String, MonitoringParamPB> params
    ) {
        validateDisplayRows(stats.input());
        // 摘要通过组 ID 唯一标识分组，保留原有的重复配置检查。
        Set<Integer> ids = new HashSet<>();
        for (MonitoringGroupBetaPB group : stats.input().groups()) {
            if (!ids.add(group.getId())) {
                throw new IllegalStateException("出入量分组 ID 重复 " + group.getId());
            }
        }
        if (!hasBalanceRecords(stats)) return List.of();
        List<BalanceGroupSummaryPB> result = new ArrayList<>();
        for (int role : DISPLAY_ROLES) {
            Group group = stats.lastGroup(role);
            if (group == null || group.series().total() == null) continue;
            TimeSeries series = group.series();
            BalanceGroupSummaryPB.Builder summary =
                summary(group.meta(), series.total(), series.meta());
            for (Item item : group.items()) {
                String code = item.param().getCode();
                MonitoringParamPB param = params.get(code);
                if (param == null || item.total() == null) continue;
                summary.addParamRecord(BalanceParamRecordPB.newBuilder()
                    .setParamCode(code).setParamName(param.getName())
                    .setSumMl(ValueMetaUtils.convertToDouble(item.total(), param.getValueMeta()))
                    .setSumStr(ValueMetaUtils.extractAndFormatParamValue(
                        item.total(), item.param().getValueMeta())));
            }
            result.add(summary.build());
        }

        // 仅配置了累计净量列的平衡组才出现在摘要中。
        MonitoringGroupBetaPB net = stats.netGroup();
        String code = MonEnums.NET_ACCUMULATED_NET_CODE;
        if (net != null && net.getParamList().stream().anyMatch(p -> code.equals(p.getCode()))) {
            GenericValuePB total = BalanceStatsCalculator.accumulatedNet(stats);
            if (total != null) {
                ValueMetaPB source = net.getSumValueMeta();
                ValueMetaPB target = displayMeta(params, code, source);
                result.add(summary(net, convert(total, source, target), target).build());
            }
        }
        return result;
    }

    // 看展示分组中有无实际入量或出量时点。实记零仍有时点，普通观察和旧合计不会产生时点。
    private static boolean hasBalanceRecords(BalanceStats stats) {
        for (int role : DISPLAY_ROLES) {
            Group group = stats.lastGroup(role);
            if (group != null && !group.series().values().isEmpty()) return true;
        }
        return false;
    }

    // 入、出组在聚合时已校验。旧页面还会读取平衡组等已配置的行，损坏时仍应中止展示。
    // 库内旧合计只做校验，不参与本次计算，也不影响只写回的用药重建。
    private static void validateDisplayRows(BalanceCalculationInput input) {
        for (MonitoringGroupBetaPB group : input.groups()) {
            if (DISPLAY_ROLES.contains(group.getBalanceRole())) continue;
            for (MonitoringParamPB param : group.getParamList()) {
                input.recordsByCode().getOrDefault(param.getCode(), List.of())
                    .forEach(BalanceCalculationInput::validateRecord);
            }
        }
    }

    private static BalanceGroupSummaryPB.Builder summary(
        MonitoringGroupBetaPB group, GenericValuePB total, ValueMetaPB displayMeta
    ) {
        // 沿用原摘要口径，数值按组类型读取，文本按该列的展示精度输出。
        return BalanceGroupSummaryPB.newBuilder()
            .setDeptMonitoringGroupId(group.getId()).setDeptMonitoringGroupName(group.getName())
            .setBalanceRole(group.getBalanceRole())
            .setSumMl(ValueMetaUtils.convertToDouble(total, group.getSumValueMeta()))
            .setSumStr(ValueMetaUtils.extractAndFormatParamValue(total, displayMeta));
    }

    private static ValueMetaPB displayMeta(
        Map<String, MonitoringParamPB> params, String code, ValueMetaPB fallback
    ) {
        MonitoringParamPB param = params.get(code);
        return param == null ? fallback : param.getValueMeta();
    }

    private static GenericValuePB convert(
        GenericValuePB value, ValueMetaPB source, ValueMetaPB target
    ) {
        return source.getValueType() == target.getValueType()
            ? value : ValueMetaUtils.convertGenericValue(value, source, target);
    }

    private static final List<Integer> DISPLAY_ROLES =
        List.of(MonEnums.BALANCE_TYPE_IN, MonEnums.BALANCE_TYPE_OUT);
    private final String zoneId;
}
