package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

public final class BgaMapper {
    private BgaMapper() {}

    public static PatientBgaRecordDetail toPatientBgaRecordDetailEntity(
        long recordId, BgaResultPB result, MonitoringParamPB param,
        String accountId, LocalDateTime now
    ) {
        GenericValuePB value = result.getValue();
        return PatientBgaRecordDetail.builder()
            .recordId(recordId)
            .monitoringParamCode(result.getParamCode())
            .paramValue(ProtoUtils.encodeGenericValue(value))
            .paramValueStr(ValueMetaUtils.extractAndFormatParamValue(value, param.getValueMeta()))
            .isDeleted(false)
            .modifiedBy(accountId)
            .modifiedAt(now)
            .build();
    }

    /** 页面按本地时间展示，字典或有效值缺失的明细沿用原规则跳过。 */
    static PatientBgaRecordPB toPatientBgaRecordPB(
        PatientBgaRecord record, List<PatientBgaRecordDetail> details,
        Map<String, MonitoringParamPB> params, String zoneId
    ) {
        PatientBgaRecordPB.Builder page = PatientBgaRecordPB.newBuilder()
            .setId(record.getId())
            .setPid(record.getPid())
            .setBgaCategoryId(record.getBgaCategoryId())
            .setBgaCategoryName(Objects.toString(record.getBgaCategoryName(), ""))
            .setEffectiveTimeIso8601(minute(record.getEffectiveTime(), zoneId))
            .setRecordedBy(Objects.toString(record.getRecordedByAccountName(), ""))
            .setRecordedAtIso8601(TimeUtils.toIso8601String(record.getRecordedAt(), zoneId))
            .setModifiedBy(Objects.toString(record.getModifiedByAccountName(), ""))
            .setReviewedBy(StrUtils.getStringOrDefault(record.getReviewedByAccountName(), ""))
            .setReviewedAtIso8601(TimeUtils.toIso8601String(record.getReviewedAt(), zoneId));
        for (PatientBgaRecordDetail detail : details) {
            MonitoringParamPB param = params.get(detail.getMonitoringParamCode());
            if (param == null) continue;
            GenericValuePB value = ProtoUtils.decodeGenericValue(detail.getParamValue());
            if (!BgaValue.matches(value, param.getValueMeta())) continue;
            page.addBgaResult(BgaResultPB.newBuilder()
                .setId(detail.getId())
                .setParamCode(detail.getMonitoringParamCode())
                .setValue(value)
                .setValueStr(ValueMetaUtils.extractAndFormatParamValue(
                    value, param.getValueMeta())));
        }
        return page.build();
    }

    /** 评分保留本地分钟顺序及保存时原文。 */
    static List<TimedGenericValuePB> toTimedGenericValues(
        ResultSet rs, String zoneId, ValueMetaPB meta
    ) throws SQLException {
        List<TimedGenericValuePB> values = new ArrayList<>();
        while (rs.next()) {
            GenericValuePB value = ProtoUtils.decodeGenericValue(rs.getString("param_value"));
            // 评分因子使用单精度数值，避免字符串、布尔值和溢出值参与比较。
            if (!BgaValue.matches(value, meta)
                || !Float.isFinite(ValueMetaUtils.convertToFloat(value, meta))) continue;
            values.add(TimedGenericValuePB.newBuilder()
                .setRecordedAtIso8601(minute(rs.getObject("effective_time",
                    LocalDateTime.class), zoneId))
                .setValue(value)
                .setValueStr(text(rs, "param_value_str"))
                .build());
        }
        values.sort(Comparator.comparing(TimedGenericValuePB::getRecordedAtIso8601));
        return values;
    }

    /** 查询已按检测时间、主记录 ID、明细 ID 排序，无活动明细的主记录也保留。 */
    static BgaReader.Report toReport(ResultSet rs) throws SQLException {
        List<PatientBgaRecord> records = new ArrayList<>();
        Map<Long, List<PatientBgaRecordDetail>> details = new LinkedHashMap<>();
        while (rs.next()) {
            long recordId = rs.getLong("id");
            if (records.isEmpty() || records.getLast().getId() != recordId) {
                records.add(toPatientBgaRecordEntity(rs));
            }
            Long detailId = rs.getObject("detail_id", Long.class);
            if (detailId == null) continue;
            details.computeIfAbsent(recordId, key -> new ArrayList<>())
                .add(PatientBgaRecordDetail.builder()
                    .id(detailId)
                    .recordId(recordId)
                    .monitoringParamCode(rs.getString("monitoring_param_code"))
                    .paramValue(rs.getString("param_value"))
                    .paramValueStr(rs.getString("param_value_str"))
                    .modifiedBy(rs.getString("detail_modified_by"))
                    .modifiedAt(rs.getObject("detail_modified_at", LocalDateTime.class))
                    .isDeleted(false)
                    .build());
        }
        return new BgaReader.Report(records, details);
    }

    private static PatientBgaRecord toPatientBgaRecordEntity(ResultSet rs) throws SQLException {
        return PatientBgaRecord.builder()
            .id(rs.getLong("id"))
            .pid(rs.getLong("pid"))
            .deptId(rs.getString("dept_id"))
            .bgaCategoryId(rs.getInt("bga_category_id"))
            .bgaCategoryName(rs.getString("bga_category_name"))
            .effectiveTime(rs.getObject("effective_time", LocalDateTime.class))
            .rawRecordId(rs.getObject("raw_record_id", Long.class))
            .lisItemCode(rs.getString("lis_item_code"))
            .fromMonitoring(rs.getBoolean("from_monitoring"))
            .recordedBy(rs.getString("recorded_by"))
            .recordedByAccountName(rs.getString("recorded_by_account_name"))
            .recordedAt(rs.getObject("recorded_at", LocalDateTime.class))
            .modifiedBy(rs.getString("modified_by"))
            .modifiedByAccountName(rs.getString("modified_by_account_name"))
            .modifiedAt(rs.getObject("modified_at", LocalDateTime.class))
            .reviewedBy(rs.getString("reviewed_by"))
            .reviewedByAccountName(rs.getString("reviewed_by_account_name"))
            .reviewedAt(rs.getObject("reviewed_at", LocalDateTime.class))
            .isDeleted(false)
            .build();
    }

    /** 按窗口和主记录 ID 合并联查行，不能按分钟合并已有的历史冲突。 */
    static Map<StatsDayWindow, List<PatientBgaRecordPB>> toDailyRecords(
        ResultSet rs, List<StatsDayWindow> windows
    ) throws SQLException {
        Map<StatsDayWindow, List<PatientBgaRecordPB>> days = new LinkedHashMap<>();
        for (StatsDayWindow window : windows) days.put(window, new ArrayList<>());
        StatsDayWindow previous = null;
        PatientBgaRecordPB.Builder record = null;
        while (rs.next()) {
            StatsDayWindow window = windows.get(rs.getInt("day_index") - 1);
            if (record == null || !window.equals(previous) || record.getId() != rs.getLong("id")) {
                if (record != null) days.get(previous).add(record.build());
                record = toPatientBgaRecordPB(rs);
                previous = window;
            }
            Long detailId = rs.getObject("detail_id", Long.class);
            if (detailId != null) record.addBgaResult(toBgaResultPB(rs, detailId));
        }
        if (record != null) days.get(previous).add(record.build());
        return days;
    }

    private static PatientBgaRecordPB.Builder toPatientBgaRecordPB(ResultSet rs)
        throws SQLException {
        LocalDateTime effectiveTime = rs.getObject("effective_time", LocalDateTime.class);
        return PatientBgaRecordPB.newBuilder()
            .setId(rs.getLong("id"))
            .setPid(rs.getLong("pid"))
            .setBgaCategoryId(rs.getInt("bga_category_id"))
            .setBgaCategoryName(text(rs, "bga_category_name"))
            .setLisItemCode(text(rs, "lis_item_code"))
            .setEffectiveTimeIso8601(minute(effectiveTime, "UTC"))
            .setRecordedBy(text(rs, "recorded_by_account_name"))
            .setRecordedAtIso8601(iso(rs, "recorded_at"))
            .setModifiedBy(text(rs, "modified_by_account_name"))
            .setReviewedBy(text(rs, "reviewed_by_account_name"))
            .setReviewedAtIso8601(iso(rs, "reviewed_at"));
    }

    private static BgaResultPB toBgaResultPB(ResultSet rs, long id) throws SQLException {
        BgaResultPB.Builder result = BgaResultPB.newBuilder()
            .setId(id)
            .setParamCode(rs.getString("monitoring_param_code"))
            .setValueStr(text(rs, "param_value_str"));
        // 有效的数字 0 编码为空串，损坏的编码保留原文且不填 value。
        GenericValuePB value = ProtoUtils.decodeGenericValue(rs.getString("param_value"));
        if (value != null) result.setValue(value);
        return result.build();
    }

    private static String minute(LocalDateTime utc, String zoneId) {
        return TimeUtils.toIso8601String(BgaMinute.floor(utc), zoneId);
    }

    private static String iso(ResultSet rs, String column) throws SQLException {
        return TimeUtils.toIso8601StringWithNanos(rs.getObject(column, LocalDateTime.class), "UTC");
    }

    private static String text(ResultSet rs, String column) throws SQLException {
        return Objects.toString(rs.getString(column), "");
    }
}
