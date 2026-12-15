package com.jingyicare.jingyi_icis_engine.service.lis;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Map;
import java.util.regex.Pattern;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.LisTimeValuePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.OverviewLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.OverviewLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.ExternalLisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 医生和护理共用的展示规则，不改写源报告，也不从字典推断患者单位或异常标志。 */
final class LisResultFormatter {
    LisResultFormatter(Map<String, ExternalLisParamPB> dictionary, String zoneId) {
        this.dictionary = dictionary;
        this.zoneId = zoneId;
    }

    record Reading(PatientLisResultPB result, LocalDateTime time, String source) {
        static Reading of(PatientLisItemPB report, PatientLisResultPB result) {
            return new Reading(result, LisMapper.displayTime(report, result),
                result.getAuthTimeIso8601().isEmpty() ? reportSource(report) : "RESULT");
        }
    }

    private static String reportSource(PatientLisItemPB report) {
        return report.getAuthTimeIso8601().isEmpty() ? "COLLECT" : "REPORT";
    }

    OverviewLisItemPB.Builder item(PatientLisItemPB report) {
        LocalDateTime time = LisMapper.reportTime(report);
        // 兼容原有整分钟的 JSON 表示，有秒及小数秒时保留原精度。
        String iso = time.getSecond() == 0 && time.getNano() == 0
            ? TimeUtils.toIso8601String(time, zoneId)
            : TimeUtils.toIso8601StringWithNanos(time, zoneId);
        return OverviewLisItemPB.newBuilder().setLisItemName(report.getLisItemName())
            .setAuthTimeIso8601(iso).setTimeSource(reportSource(report));
    }

    Comparator<OverviewLisResultPB> displayOrder() {
        return Comparator.comparingInt((OverviewLisResultPB value) -> {
            ExternalLisParamPB param = dictionary.get(value.getLisResultCode());
            return param == null ? Integer.MAX_VALUE : param.getDisplayOrder();
        }).thenComparing(OverviewLisResultPB::getLisResultCode)
            .thenComparingLong(OverviewLisResultPB::getResultId);
    }

    OverviewLisResultPB.Builder result(Reading reading) {
        PatientLisResultPB raw = reading.result();
        String code = raw.getExternalParamCode();
        ExternalLisParamPB param = dictionary.getOrDefault(code,
            ExternalLisParamPB.getDefaultInstance());
        ValueMetaPB meta = param.getValueMeta();
        String name = raw.getExternalParamName();
        if (name.isBlank()) name = param.getParamName();
        OverviewLisResultPB.Builder out = OverviewLisResultPB.newBuilder()
            .setReportId(raw.getReportId()).setResultId(raw.getId())
            .setLisResultCode(code).setLisResultName(name.isBlank() ? code : name)
            .setRecordedAtIso8601(TimeUtils.toIso8601StringWithNanos(reading.time(), zoneId))
            .setTimeSource(reading.source())
            .setAlarmFlag(raw.getAlarmFlag()).setDangerFlag(raw.getDangerFlag())
            .setResultUnit(raw.getUnit()).setResultValueStr(raw.getResultStr())
            .setResultValue(value(raw.getResultStr(), meta));

        // 正常范围和危险范围独立回退。报告只给一端时绝不拼接另一个来源。
        // 字典回退沿用参数配置的小数位，较小的非零界限可能显示为零。报告原文不舍入。
        boolean fallback = ValueMetaUtils.isNumber(meta) && !raw.getUnit().isBlank()
            && raw.getUnit().strip().equals(meta.getUnit().strip());
        String min = raw.getNormalMinStr();
        String max = raw.getNormalMaxStr();
        if (fallback && min.isBlank() && max.isBlank()) {
            if (meta.hasLowerLimit()) out.setNormalMin(meta.getLowerLimit()).setNormalMinStr(
                ValueMetaUtils.extractAndFormatParamValue(meta.getLowerLimit(), meta));
            if (meta.hasUpperLimit()) out.setNormalMax(meta.getUpperLimit()).setNormalMaxStr(
                ValueMetaUtils.extractAndFormatParamValue(meta.getUpperLimit(), meta));
        } else {
            if (!min.isBlank()) out.setNormalMinStr(min).setNormalMin(value(min, meta));
            if (!max.isBlank()) out.setNormalMaxStr(max).setNormalMax(value(max, meta));
        }
        min = raw.getDangerMinStr();
        max = raw.getDangerMaxStr();
        if (fallback && min.isBlank() && max.isBlank()) {
            if (param.hasDangerMin()) out.setDangerMin(param.getDangerMin()).setDangerMinStr(
                ValueMetaUtils.extractAndFormatParamValue(param.getDangerMin(), meta));
            if (param.hasDangerMax()) out.setDangerMax(param.getDangerMax()).setDangerMaxStr(
                ValueMetaUtils.extractAndFormatParamValue(param.getDangerMax(), meta));
        } else {
            if (!min.isBlank()) out.setDangerMinStr(min).setDangerMin(value(min, meta));
            if (!max.isBlank()) out.setDangerMaxStr(max).setDangerMax(value(max, meta));
        }
        return out;
    }

    LisTimeValuePB trendPoint(Reading reading, String unit) {
        PatientLisResultPB raw = reading.result();
        if (unit.isBlank() || !unit.strip().equals(raw.getUnit().strip())) return null;
        ExternalLisParamPB param = dictionary.get(raw.getExternalParamCode());
        ValueMetaPB meta = param == null ? ValueMetaPB.getDefaultInstance() : param.getValueMeta();
        GenericValuePB number = number(raw.getResultStr(), meta);
        if (number == null) return null;
        return LisTimeValuePB.newBuilder().setValue(number).setValueStr(raw.getResultStr())
            .setAlarmFlag(raw.getAlarmFlag()).setDangerFlag(raw.getDangerFlag())
            .setRecordedAtIso8601(TimeUtils.toIso8601StringWithNanos(reading.time(), zoneId))
            .setTimeSource(reading.source()).build();
    }

    private static GenericValuePB value(String raw, ValueMetaPB meta) {
        GenericValuePB number = number(raw, meta);
        return number == null ? GenericValuePB.newBuilder().setStrVal(raw).build() : number;
    }

    // 文本、比较符和非有限数不能变成数值零。缺字典时仅为纯数字附带兼容的数值字段。
    private static GenericValuePB number(String raw, ValueMetaPB meta) {
        String text = raw.strip();
        if (!NUMBER.matcher(text).matches()) return null;
        try {
            GenericValuePB.Builder value = GenericValuePB.newBuilder();
            return switch (meta.getValueType()) {
                case NOT_USED, FLOAT -> {
                    float n = Float.parseFloat(text);
                    yield Float.isFinite(n) ? value.setFloatVal(n).build() : null;
                }
                case DOUBLE -> {
                    double n = Double.parseDouble(text);
                    yield Double.isFinite(n) ? value.setDoubleVal(n).build() : null;
                }
                case INT32 -> value.setInt32Val(Integer.parseInt(text)).build();
                case INT64 -> value.setInt64Val(Long.parseLong(text)).build();
                default -> null;
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final Pattern NUMBER =
        Pattern.compile("[+-]?(?:[0-9]+(?:[.][0-9]*)?|[.][0-9]+)(?:[eE][+-]?[0-9]+)?");
    private final Map<String, ExternalLisParamPB> dictionary;
    private final String zoneId;
}
