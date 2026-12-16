package com.jingyicare.jingyi_icis_engine.service.tubes.records;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeAttr;
import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeStatusRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.*;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeEnums;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

final class PatientTubeMapper {
    private PatientTubeMapper() {}

    static GetPatientTubeRecordsResp toRecordsResp(
        ResultSet rs, ConfigProtoService config, LocalDateTime now
    ) throws SQLException {
        String zone = config.getConfig().getZoneId();
        TubeEnums codes = config.getConfig().getTube().getEnums();
        GetPatientTubeRecordsResp.Builder result = GetPatientTubeRecordsResp.newBuilder()
            .setRt(config.getReturnCode(StatusCode.OK));
        PatientTubeRecordPB.Builder record = null;
        while (rs.next()) {
            long id = rs.getLong("id");
            if (record == null || record.getPatientTubeRecordId() != id) {
                LocalDateTime start = rs.getObject("inserted_at", LocalDateTime.class);
                LocalDateTime end = rs.getObject("removed_at", LocalDateTime.class);
                // 当地自然日，沿用首尾两天均计入的展示规则。
                int days = 1 + (int) ChronoUnit.DAYS.between(
                    TimeUtils.getLocalDateTimeFromUtc(start, zone).toLocalDate(),
                    TimeUtils.getLocalDateTimeFromUtc(end == null ? now : end, zone).toLocalDate());
                if (record != null) result.addRecord(record);
                record = toRecordPB(rs, codes, zone).setDurationDays(days)
                    .setShiftDataFilled(rs.getBoolean("filled") ? 1 : 0);
            }
            int attr = rs.getInt("tube_attr_id");
            if (!rs.wasNull()) {
                record.addAttributesBuilder().setTubeAttrId(attr).setValue(rs.getString("value"));
            }
        }
        if (record != null) result.addRecord(record);
        return result.build();
    }

    /** 快照不传页面时区，保留 UTC 时刻原始精度。 */
    static PatientTubeRecordPB.Builder toRecordPB(
        ResultSet rs, TubeEnums codes, String zone
    ) throws SQLException {
        LocalDateTime start = rs.getObject("inserted_at", LocalDateTime.class);
        LocalDateTime end = rs.getObject("removed_at", LocalDateTime.class);
        int status = rs.getBoolean("is_deleted")
            ? codes.getPatientTubeStatusDeleted().getId()
            : end == null ? codes.getPatientTubeStatusInserted().getId()
                : codes.getPatientTubeStatusRemoved().getId();
        String inserted = rs.getString("inserted_by");
        String removed = Objects.toString(rs.getString("removed_by"), "");
        return PatientTubeRecordPB.newBuilder().setPatientTubeRecordId(rs.getLong("id"))
            .setTubeName(rs.getString("tube_name")).setTubeTypeId(rs.getInt("tube_type_id"))
            .setStatus(status).setInsertedBy(inserted).setRemovedBy(removed)
            .setInsertedByAccountName(Objects.toString(
                rs.getString("inserted_by_account_name"), inserted))
            .setRemovedByAccountName(Objects.toString(
                rs.getString("removed_by_account_name"), removed))
            .setInsertedAtIso8601(format(start, zone))
            .setRemovedAtIso8601(format(end, zone))
            .setPlannedRemovalAtIso8601(format(
                rs.getObject("planned_removal_at", LocalDateTime.class), zone))
            .setIsRetainedOnDischarge(rs.getBoolean("is_retained_on_discharge") ? 1 : 0)
            .setRemovalReason(Objects.toString(rs.getString("removal_reason"), ""))
            .setNote(Objects.toString(rs.getString("note"), ""));
    }

    private static String format(LocalDateTime time, String zone) {
        if (zone == null) return TimeUtils.toIso8601StringWithNanos(time, "UTC");
        // 整分钟保持原格式。维护组按原时刻删除，不可把同一分钟的不同记录折叠到整分。
        if (time != null && (time.getSecond() != 0 || time.getNano() != 0)) {
            return TimeUtils.toIso8601StringWithNanos(time, zone);
        }
        return TimeUtils.toIso8601String(time, zone);
    }

    static GetPatientTubeStatusResp toStatusResp(
        ResultSet rs, ConfigProtoService config, int size
    ) throws SQLException {
        GetPatientTubeStatusResp.Builder result = GetPatientTubeStatusResp.newBuilder();
        if (!rs.next()) {
            return result.setRt(config.getReturnCode(StatusCode.PATIENT_TUBE_NOT_FOUND)).build();
        }
        result.setRt(config.getReturnCode(StatusCode.OK));
        if (size > 0) {
            int total = rs.getInt("total");
            result.setNumRows(total).setNumPages((int) Math.ceil((double) total / size));
        }
        String zone = config.getConfig().getZoneId();
        TubeTimeStatusValListPB.Builder group = null;
        LocalDateTime last = null;
        do {
            LocalDateTime time = rs.getObject("recorded_at", LocalDateTime.class);
            if (time == null) break;
            if (!time.equals(last)) {
                String account = rs.getString("recorded_by");
                group = result.addTimeStatusBuilder()
                    .setRecordedAtIso8601(format(time, zone))
                    .setRecordedBy(account)
                    .setRecordedByAccountName(Objects.toString(
                        rs.getString("recorded_by_account_name"), account));
                last = time;
            }
            group.addStatusBuilder().setTubeStatusId(rs.getInt("tube_status_id"))
                .setValue(rs.getString("value"));
        } while (rs.next());
        return result.build();
    }

    static PatientTubeAttr toPatientTubeAttrEntity(long id, TubeAttributePB attr) {
        return PatientTubeAttr.builder().patientTubeRecordId(id)
            .tubeAttrId(attr.getTubeAttrId()).value(attr.getValue()).build();
    }

    static PatientTubeStatusRecord toPatientTubeStatusRecordEntity(
        long id, TubeStatusValPB item, LocalDateTime time, CurrentAccount account
    ) {
        return PatientTubeStatusRecord.builder().patientTubeRecordId(id)
            .tubeStatusId(item.getTubeStatusId()).value(item.getValue())
            .recordedBy(account.autoAcctId()).recordedByAccountName(account.acctName())
            .recordedAt(time).isDeleted(false).build();
    }
}
