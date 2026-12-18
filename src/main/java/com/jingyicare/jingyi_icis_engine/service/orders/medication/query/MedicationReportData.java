package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecordStat;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayActionPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationIntakeHourPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationReportExecutionPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 快照保留执行和医嘱组的各自原值。给药途径、排除名单及剂量展示按本次查询的配置计算。 */
public record MedicationReportData(
    List<MedicationExecutionRecord> records,
    Map<Long, MedicationOrderGroup> groups,
    Map<Long, List<MedicationExecutionAction>> actions,
    Map<Long, List<MedicationExecutionRecordStat>> stats
) {
    static MedicationReportExecutionPB encode(
        MedicationExecutionRecord record, MedicationOrderGroup group,
        List<MedicationExecutionAction> actions, List<MedicationExecutionRecordStat> stats
    ) {
        MedicationReportExecutionPB.Builder result = MedicationReportExecutionPB.newBuilder()
            .setExecutionId(record.getId()).setOrderGroupId(record.getMedicationOrderGroupId())
            .setStartTimeIso8601(TimeUtils.toIso8601StringWithNanos(record.getStartTime(), "UTC"))
            .setAdministrationRouteCode(record.getAdministrationRouteCode())
            .setDosageGroupPb(record.getMedicationDosageGroup());
        if (group != null) {
            result.setOrderDosageGroupPb(group.getMedicationDosageGroup());
            if (group.getAdministrationRouteCode() != null) {
                result.setGroupRouteCode(group.getAdministrationRouteCode());
            }
        }
        if (record.getEndTime() != null) {
            result.setEndTimeIso8601(
                TimeUtils.toIso8601StringWithNanos(record.getEndTime(), "UTC"));
        }
        if (record.getIsContinuous() != null) result.setIsContinuous(record.getIsContinuous());
        for (MedicationExecutionAction action : actions) {
            result.addAction(MedicationExecutionDayMapper.toAction(action));
        }
        for (MedicationExecutionRecordStat stat : stats) {
            result.addStoredHour(MedicationIntakeHourPB.newBuilder()
                .setHourStartIso8601(TimeUtils.toIso8601StringWithNanos(stat.getStatsTime(), "UTC"))
                .setIntakeMl(stat.getConsumedMl()));
        }
        return result.build();
    }

    public static MedicationReportData started(
        PatientSnapshotPB snapshot, LocalDateTime start, LocalDateTime end
    ) {
        return decode(snapshot, start, end, true);
    }

    public static MedicationReportData overlapping(
        PatientSnapshotPB snapshot, LocalDateTime start, LocalDateTime end
    ) {
        return decode(snapshot, start, end, false);
    }

    private static MedicationReportData decode(
        PatientSnapshotPB snapshot, LocalDateTime start, LocalDateTime end, boolean started
    ) {
        List<MedicationExecutionRecord> records = new ArrayList<>();
        Map<Long, MedicationOrderGroup> groups = new HashMap<>();
        Map<Long, List<MedicationExecutionAction>> actions = new HashMap<>();
        Map<Long, List<MedicationExecutionRecordStat>> stats = new HashMap<>();
        for (MedicationReportExecutionPB item : snapshot.getMedicationReport().getExecutionList()) {
            LocalDateTime from = TimeUtils.fromIso8601String(item.getStartTimeIso8601(), "UTC");
            LocalDateTime to = TimeUtils.fromIso8601String(item.getEndTimeIso8601(), "UTC");
            if (from == null || !from.isBefore(end)) continue;
            if (started ? from.isBefore(start) : to != null && to.isBefore(start)) continue;
            long id = item.getExecutionId();
            long groupId = item.getOrderGroupId();
            records.add(MedicationExecutionRecord.builder().id(id).patientId(snapshot.getPid())
                .medicationOrderGroupId(groupId).startTime(from).endTime(to)
                .administrationRouteCode(item.getAdministrationRouteCode())
                .medicationDosageGroup(item.getDosageGroupPb())
                .isContinuous(item.hasIsContinuous() ? item.getIsContinuous() : null).build());
            if (item.hasOrderDosageGroupPb()) {
                groups.computeIfAbsent(groupId, key -> MedicationOrderGroup.builder().id(key)
                    .administrationRouteCode(item.getGroupRouteCode())
                    .medicationDosageGroup(item.getOrderDosageGroupPb()).build());
            }
            if (item.getActionCount() > 0) {
                List<MedicationExecutionAction> active = new ArrayList<>();
                for (MedicationExecutionDayActionPB action : item.getActionList()) {
                    active.add(MedicationExecutionAction.builder().id(action.getActionId())
                        .medicationExecutionRecordId(id).actionType(action.getActionType())
                        .createdAt(TimeUtils.fromIso8601String(
                            action.getActionTimeIso8601(), "UTC"))
                        .createAccountId(action.getOperatorAccountId())
                        .administrationRate(action.getAdministrationRateMlH())
                        .intakeVolMl(action.getIntakeMl()).isDeleted(false)
                        .medicationRate(action.hasRateCalculation()
                            ? ProtoUtils.encodeMedicationRateCalculation(
                                action.getRateCalculation())
                            : null).build());
                }
                actions.put(id, active);
            }
            if (started) continue;
            for (MedicationIntakeHourPB hour : item.getStoredHourList()) {
                LocalDateTime time = TimeUtils.fromIso8601String(hour.getHourStartIso8601(), "UTC");
                if (time == null || time.isBefore(start) || !time.isBefore(end)) continue;
                stats.computeIfAbsent(id, key -> new ArrayList<>()).add(
                    MedicationExecutionRecordStat.builder().exeRecordId(id).groupId(groupId)
                        .statsTime(time).consumedMl(hour.getIntakeMl()).build());
            }
        }
        records.sort(Comparator.comparing(MedicationExecutionRecord::getStartTime)
            .thenComparing(MedicationExecutionRecord::getId));
        return new MedicationReportData(records, groups, actions, stats);
    }
}
