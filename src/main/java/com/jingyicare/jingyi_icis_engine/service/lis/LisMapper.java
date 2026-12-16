package com.jingyicare.jingyi_icis_engine.service.lis;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 保留原报告、结果各自的时间和原文。选用哪个时间只影响筛选和展示。 */
public final class LisMapper {
    private LisMapper() {}

    public static LocalDateTime time(String iso) {
        return TimeUtils.fromIso8601String(iso, "UTC");
    }

    public static LocalDateTime reportTime(PatientLisItemPB item) {
        return time(item.getAuthTimeIso8601().isEmpty()
            ? item.getCollectTimeIso8601() : item.getAuthTimeIso8601());
    }

    /** 标准码查询只认批准时间，不回退到采集时间。 */
    public static LocalDateTime resultTime(PatientLisItemPB item, PatientLisResultPB result) {
        return time(result.getAuthTimeIso8601().isEmpty()
            ? item.getAuthTimeIso8601() : result.getAuthTimeIso8601());
    }

    /** 检验评估以采集为先，确实缺失时按结果批准、报告批准依次回退。 */
    public static LocalDateTime collectionTime(PatientLisItemPB item, PatientLisResultPB result) {
        return item.getCollectTimeIso8601().isEmpty()
            ? resultTime(item, result) : time(item.getCollectTimeIso8601());
    }

    /** 医生、护理与血气允许以采集时间展示尚未批准的报告。 */
    public static LocalDateTime displayTime(PatientLisItemPB item, PatientLisResultPB result) {
        return result.getAuthTimeIso8601().isEmpty()
            ? reportTime(item) : time(result.getAuthTimeIso8601());
    }

    static List<PatientLisItemPB> headers(ResultSet rs) throws SQLException {
        List<PatientLisItemPB> items = new ArrayList<>();
        while (rs.next()) items.add(toPatientLisItemPB(rs).build());
        return items;
    }

    static List<PatientLisItemPB> reports(ResultSet rs) throws SQLException {
        return reports(rs, false);
    }

    // SQL 按报告时间、报告 ID、结果 ID 排序，逐行合并，只转换一次报告头。
    static List<PatientLisItemPB> reports(ResultSet rs, boolean versionsOnly) throws SQLException {
        List<PatientLisItemPB> items = new ArrayList<>();
        PatientLisItemPB.Builder item = null;
        while (rs.next()) {
            if (item == null || !item.getReportId().equals(rs.getString("report_id"))) {
                if (item != null) items.add(item.build());
                item = toPatientLisItemPB(rs);
            }
            item.addResults(toPatientLisResultPB(rs, versionsOnly));
        }
        if (item != null) items.add(item.build());
        return items;
    }

    private static PatientLisItemPB.Builder toPatientLisItemPB(ResultSet rs) throws SQLException {
        return PatientLisItemPB.newBuilder()
            .setReportId(rs.getString("report_id"))
            .setHisPid(rs.getString("his_pid"))
            .setLisItemName(text(rs, "lis_item_name"))
            .setLisItemShortName(text(rs, "lis_item_short_name"))
            .setLisItemCode(text(rs, "lis_item_code"))
            .setOrderId(text(rs, "order_id"))
            .setOrderDept(text(rs, "order_dept"))
            .setOrderDeptId(text(rs, "order_dept_id"))
            .setOrderDoctor(text(rs, "order_doctor"))
            .setOrderDoctorId(text(rs, "order_doctor_id"))
            .setSampleId(text(rs, "sample_id"))
            .setSampleName(text(rs, "sample_name"))
            .setCollectTimeIso8601(iso(rs, "collect_time"))
            .setReceiveTimeIso8601(iso(rs, "receive_time"))
            .setAuthTimeIso8601(iso(rs, "auth_time"))
            .setAuthDoctor(text(rs, "auth_doctor"))
            .setStatus(text(rs, "status"));
    }

    private static PatientLisResultPB toPatientLisResultPB(
        ResultSet rs, boolean versionsOnly
    ) throws SQLException {
        PatientLisResultPB.Builder result = PatientLisResultPB.newBuilder()
            .setId(rs.getLong("id"))
            .setReportId(rs.getString("report_id"))
            .setAuthTimeIso8601(iso(rs, "result_auth_time"))
            .setModifiedAtIso8601(iso(rs, "modified_at"));
        if (versionsOnly) return result.build();
        return result.setExternalParamCode(rs.getString("external_param_code"))
            .setExternalParamName(text(rs, "external_param_name"))
            .setUnit(text(rs, "unit"))
            .setResultStr(text(rs, "result_str"))
            .setAuthDoctor(text(rs, "result_auth_doctor"))
            .setNotes(text(rs, "notes"))
            .setAlarmFlag(text(rs, "alarm_flag"))
            .setDangerFlag(text(rs, "danger_flag"))
            .setNormalMinStr(text(rs, "normal_min_str"))
            .setNormalMaxStr(text(rs, "normal_max_str"))
            .setDangerMinStr(text(rs, "danger_min_str"))
            .setDangerMaxStr(text(rs, "danger_max_str"))
            .build();
    }

    private static String text(ResultSet rs, String column) throws SQLException {
        return Objects.toString(rs.getString(column), "");
    }

    private static String iso(ResultSet rs, String column) throws SQLException {
        return TimeUtils.toIso8601StringWithNanos(rs.getObject(column, LocalDateTime.class), "UTC");
    }
}
