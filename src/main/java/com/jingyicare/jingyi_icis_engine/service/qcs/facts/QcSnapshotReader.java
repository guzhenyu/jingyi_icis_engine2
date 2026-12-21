package com.jingyicare.jingyi_icis_engine.service.qcs.facts;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 在事务外合并同一患者的读取，锁和回写由快照服务统一管理。 */
@Service
public class QcSnapshotReader {
    public QcSnapshotReader(
        QcSnapshotPlan planner, SnapshotService snapshots, ConfigProtoService config
    ) {
        this.planner = planner;
        this.snapshots = snapshots;
        this.zoneId = config.getZoneId();
    }

    public static class ReadFailure extends RuntimeException {
        public ReadFailure(String message) {
            super(message);
        }

        public ReadFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public List<PatientSnapshotPB> read(PatientRecord patient, List<QcSnapshotPlan.Range> ranges) {
        try {
            Map<StatsDayWindow, Set<Kind>> plan = planner.plan(patient.getDeptId(), ranges);
            if (plan.isEmpty()) return List.of();
            Pair<ReturnCode, List<PatientSnapshotPB>> result = snapshots.get(
                patient.getId(), patient.getDeptId(), plan);
            if (result.getFirst().getCode() != StatusCode.OK_VALUE) {
                throw new ReadFailure("患者快照刷新失败，状态码 " + result.getFirst().getCode());
            }
            Map<Slot, Set<Kind>> pending = new HashMap<>();
            plan.forEach((window, kinds) -> pending.put(slot(window), kinds));
            List<PatientSnapshotPB> selected = new ArrayList<>();
            for (PatientSnapshotPB day : result.getSecond()) {
                Set<Kind> kinds = pending.remove(slot(day));
                if (day.getPid() != patient.getId() || kinds == null) {
                    throw new ReadFailure("患者快照与请求的统计窗口不符");
                }
                selected.add(project(day, kinds));
            }
            if (!pending.isEmpty()) throw new ReadFailure("患者快照缺少请求的统计窗口");
            return List.copyOf(selected);
        } catch (ReadFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ReadFailure("患者快照取数失败", e);
        }
    }

    private record Slot(String date, LocalDateTime gapStart, LocalDateTime gapEnd) {}

    private Slot slot(StatsDayWindow window) {
        if (window.dayMidnightUtc() == null) {
            return new Slot("", window.monitoringStartUtc(), window.monitoringEndUtc());
        }
        String date = TimeUtils.getLocalDateTimeFromUtc(window.dayMidnightUtc(), zoneId)
            .toLocalDate().toString();
        return new Slot(date, null, null);
    }

    private Slot slot(PatientSnapshotPB row) {
        if (!row.getStatisticsDate().isEmpty()) {
            return new Slot(row.getStatisticsDate(), null, null);
        }
        return new Slot("", TimeUtils.fromIso8601String(row.getMonitoringStartIso8601(), "UTC"),
            TimeUtils.fromIso8601String(row.getMonitoringEndIso8601(), "UTC"));
    }

    // 整行中未请求的模块可能已失效。只传递选定的事实，舍弃护理报表预录动作和无关字段。
    private PatientSnapshotPB project(PatientSnapshotPB day, Set<Kind> kinds) {
        PatientSnapshotPB.Builder result = PatientSnapshotPB.newBuilder()
            .setPid(day.getPid()).setStatisticsDate(day.getStatisticsDate())
            .setMonitoringStartIso8601(day.getMonitoringStartIso8601())
            .setMonitoringEndIso8601(day.getMonitoringEndIso8601())
            .setBalanceStartIso8601(day.getBalanceStartIso8601())
            .setBalanceEndIso8601(day.getBalanceEndIso8601());
        for (Kind kind : kinds) {
            switch (kind) {
                case NURSING_RECORD -> result.addAllNursingRecords(day.getNursingRecordsList())
                    .setNursingRecordSaIso8601(day.getNursingRecordSaIso8601());
                case SCORE_GROUP -> result.addAllScoreGroups(day.getScoreGroupsList())
                    .addAllScoreRecordFacts(day.getScoreRecordFactsList())
                    .setScoreGroupSaIso8601(day.getScoreGroupSaIso8601());
                case MEDICATION_EXECUTION -> result
                    .addAllMedicationExecutions(day.getMedicationExecutionsList())
                    .setMedicationExecutionSaIso8601(day.getMedicationExecutionSaIso8601())
                    .setMedicationExecutionHourlySaIso8601(
                        day.getMedicationExecutionHourlySaIso8601());
                case NURSING_ORDER_COMPLETION -> result
                    .addAllNursingOrderCompletions(day.getNursingOrderCompletionsList())
                    .setNursingOrderCompletionSaIso8601(day.getNursingOrderCompletionSaIso8601());
                case OBSERVATION -> result.setObservation(day.getObservation())
                    .setObservationSaIso8601(day.getObservationSaIso8601());
                case BALANCE -> result.setBalance(day.getBalance())
                    .setBalanceSaIso8601(day.getBalanceSaIso8601());
                case LIS_ITEM -> result.addAllLisItems(day.getLisItemsList())
                    .addAllLisCollectionSupplements(day.getLisCollectionSupplementsList())
                    .setLisItemSaIso8601(day.getLisItemSaIso8601());
                case TUBE_RECORD -> result.addAllTubeRecords(day.getTubeRecordsList())
                    .setTubeRecordSaIso8601(day.getTubeRecordSaIso8601());
                case DOCTOR_SCORE -> result.setDoctorScore(day.getDoctorScore())
                    .setDoctorScoreSaIso8601(day.getDoctorScoreSaIso8601());
                case BGA_RECORD -> result.addAllBgaRecords(day.getBgaRecordsList())
                    .setBgaRecordSaIso8601(day.getBgaRecordSaIso8601());
                case SKINCARE -> result.addAllSkincarePlans(day.getSkincarePlansList())
                    .addAllSkincareRecords(day.getSkincareRecordsList())
                    .addAllSkincareRecordPlans(day.getSkincareRecordPlansList())
                    .setSkincareSaIso8601(day.getSkincareSaIso8601());
            }
        }
        return result.build();
    }

    private final QcSnapshotPlan planner;
    private final SnapshotService snapshots;
    private final String zoneId;
}
