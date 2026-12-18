package com.jingyicare.jingyi_icis_engine.service.skincares;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincarePlanPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincareRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareQueries;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 计划持续区间和护理记录时点分别批量读取，由快照调用方持有同一患者锁和事务。 */
@Service
@RequiredArgsConstructor
public class SkincareSnapshotReader {
    public record Facts(
        List<PatientSkincarePlanPB> plans, List<PatientSkincareRecordPB> records,
        List<PatientSkincarePlanPB> recordPlans
    ) {}

    public List<Facts> read(long pid, MonitoringWindows windows) {
        List<Day> days = Stream.generate(Day::new).limit(windows.starts().size()).toList();
        queries.plans(pid, windows, rs -> {
            while (rs.next()) days.get(rs.getInt("day_index") - 1).plan(rs);
            return null;
        });
        queries.records(pid, windows, rs -> {
            while (rs.next()) days.get(rs.getInt("day_index") - 1).recordRow(rs);
            return null;
        });
        return days.stream().map(Day::facts).toList();
    }

    private static final class Day {
        void plan(ResultSet rs) throws SQLException {
            long id = rs.getLong("id");
            List<PatientSkincarePlanPB.Builder> plans = rs.getBoolean("in_window")
                ? activePlans : recordPlans;
            if (plans.isEmpty() || plans.getLast().getId() != id) {
                plans.add(PatientSkincarePlanPB.newBuilder().setId(id)
                    .setPid(rs.getLong("pid")).setDeptId(rs.getString("dept_id"))
                    .setSkincareTypeId(rs.getInt("skincare_type_id"))
                    .setCreatedAtIso8601(time(rs, "created_at"))
                    .setAuditedAtIso8601(time(rs, "audited_at"))
                    .setCreatedBy(Objects.toString(rs.getString("created_by"), ""))
                    .setAuditedBy(Objects.toString(rs.getString("audited_by"), "")));
            }
            Long attr = rs.getObject("attr_id", Long.class);
            if (attr != null) plans.getLast().addAttrBuilder().setId(attr)
                .setPatientSkincarePlanId(id).setSkincareAttrId(rs.getInt("skincare_attr_id"))
                .setValue(value(rs));
        }

        void recordRow(ResultSet rs) throws SQLException {
            long id = rs.getLong("id");
            if (records.isEmpty() || records.getLast().getId() != id) {
                records.add(PatientSkincareRecordPB.newBuilder().setId(id)
                    .setPid(rs.getLong("pid")).setDeptId(rs.getString("dept_id"))
                    .setPatientSkincarePlanId(rs.getLong("patient_skincare_plan_id"))
                    .setModifiedBy(Objects.toString(rs.getString("modified_by"), ""))
                    .setCreatedAtIso8601(time(rs, "created_at")));
            }
            Long attr = rs.getObject("attr_id", Long.class);
            if (attr != null) records.getLast().addAttrBuilder().setId(attr)
                .setPatientSkincareRecordId(id).setSkincareAttrId(rs.getInt("skincare_attr_id"))
                .setValue(value(rs));
        }

        Facts facts() {
            return new Facts(
                activePlans.stream().map(PatientSkincarePlanPB.Builder::build).toList(),
                records.stream().map(PatientSkincareRecordPB.Builder::build).toList(),
                recordPlans.stream().map(PatientSkincarePlanPB.Builder::build).toList());
        }

        private final List<PatientSkincarePlanPB.Builder> activePlans = new ArrayList<>();
        private final List<PatientSkincarePlanPB.Builder> recordPlans = new ArrayList<>();
        private final List<PatientSkincareRecordPB.Builder> records = new ArrayList<>();
    }

    private static String time(ResultSet rs, String column) throws SQLException {
        return TimeUtils.toIso8601StringWithNanos(rs.getObject(column, LocalDateTime.class), "UTC");
    }

    private static GenericValuePB value(ResultSet rs) throws SQLException {
        GenericValuePB value = ProtoUtils.decodeGenericValue(rs.getString("value"));
        if (value == null) throw new IllegalStateException("皮肤护理快照属性编码无效");
        return value;
    }

    private final PatientSkincareQueries queries;
}
