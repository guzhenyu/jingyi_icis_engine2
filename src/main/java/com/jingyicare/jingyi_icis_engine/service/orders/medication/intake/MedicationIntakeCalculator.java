package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.FluidIntakePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Slf4j
public final class MedicationIntakeCalculator {
    private MedicationIntakeCalculator() {}

    /** 回放有效动作，保留统计日起点前的消耗，只输出本窗口内实际发生的入量。 */
    public static Map<LocalDateTime, Double> calculateHours(
        boolean continuous, MedicationDosageGroupPB dosage, List<MedicationExecutionAction> actions,
        LocalDateTime startUtc, LocalDateTime endUtc, LocalDateTime snapshotAt
    ) {
        LocalDateTime cutoff = snapshotAt.isBefore(endUtc) ? snapshotAt : endUtc;
        List<MedicationExecutionAction> observed = actions.stream()
            .takeWhile(action -> action.getCreatedAt().isBefore(endUtc)
                && !action.getCreatedAt().isAfter(snapshotAt))
            .toList();
        FluidIntakeData result = new FluidIntakeData(
            totalVolumeMl(dosage), cutoff, "UTC", startUtc);
        replay(continuous, observed, result);
        return result.intakeMap;
    }

    static double totalVolumeMl(MedicationDosageGroupPB dosage) {
        return dosage.getMdList().stream().mapToDouble(MedicationDosagePB::getIntakeVolMl).sum();
    }

    // 动作按实际业务顺序传入。沿用既有逐小时分桶、快推和药液余量规则。
    static void replay(
        Boolean continuous, List<MedicationExecutionAction> actions, /* OUT */ FluidIntakeData data
    ) {
        if (actions == null) return;

        if (continuous) {
            for (int i = 0; i < actions.size() && !data.isLeftZero(); ++i) {
                MedicationExecutionAction action = actions.get(i);
                LocalDateTime actionUtc = action.getCreatedAt();

                if (Objects.equals(action.getActionType(), ACTION_TYPE_COMPLETE)) {
                    data.complete(actionUtc, 0.0);
                    break;
                }
                if (Objects.equals(action.getActionType(), ACTION_TYPE_PAUSE)) {
                    data.pause(actionUtc, i == actions.size() - 1);
                    continue;
                }
                if (Objects.equals(action.getActionType(), ACTION_TYPE_FAST_PUSH)) {
                    if (data.addIntakeStats(actionUtc, action.getIntakeVolMl(), 0L)) break;
                } else {  // ACTION_TYPE_START, ACTION_TYPE_ADJUST_SPEED, ACTION_TYPE_RESUME
                    data.mlPerHour = action.getAdministrationRate();
                }

                if (data.mlPerHour <= 0) {
                    log.error("Invalid rate: {}, action: {}", data.mlPerHour, action);
                    continue;
                }

                LocalDateTime actionEndUtc = (i + 1 < actions.size()) ?
                    actions.get(i + 1).getCreatedAt() : data.calcTimeUtc;
                while (actionUtc.isBefore(actionEndUtc) && !data.isLeftZero()) {
                    LocalDateTime nextHour = actionUtc.plusHours(1).truncatedTo(ChronoUnit.HOURS);

                    LocalDateTime end = nextHour.isBefore(actionEndUtc) ? nextHour : actionEndUtc;
                    if (data.addTimedIntake(actionUtc, end)) break;
                    actionUtc = nextHour; // 进入下一个小时
                }
            }
            if (data.mlPerHour > 0 && !data.isLeftZero()) {
                data.estimatedFinishTime = data.calcTimeUtc.plusSeconds(
                    Math.round(data.leftMl / data.mlPerHour * 3600));
            }
        } else {
            for (MedicationExecutionAction action : actions) {
                boolean finished =
                    data.addIntakeStats(action.getCreatedAt(), action.getIntakeVolMl(), 0L);
                if (finished) break;
            }
        }
    }

    static class FluidIntakeData {
        public FluidIntakeData(Double totalMl, LocalDateTime calcTimeUtc, String ZONE_ID) {
            this(totalMl, calcTimeUtc, ZONE_ID, null);
        }

        private FluidIntakeData(
            Double totalMl, LocalDateTime calcTimeUtc, String zoneId, LocalDateTime recordFromUtc
        ) {
            this.ZONE_ID = zoneId;
            this.recordFromUtc = recordFromUtc;
            this.totalMl = totalMl;
            this.calcTimeUtc = calcTimeUtc == null ? TimeUtils.getNowUtc() : calcTimeUtc;
            this.intakeMap = new HashMap<>();

            this.leftMl = totalMl;
            this.finishTime = null;
            this.mlPerHour = 0.0;
            this.estimatedFinishTime = null;
        }

        public Boolean isLeftZero() {
            return leftMl <= Consts.EPS;
        }

        public Double getRemainingMl() {
            return leftMl;
        }

        public Double getUsedMl() {
            if (totalMl == null || leftMl == null) return 0.0;
            return Math.max(0.0, totalMl - leftMl);
        }

        private boolean addTimedIntake(LocalDateTime start, LocalDateTime end) {
            long minutes = ChronoUnit.MINUTES.between(start, end);
            if (recordFromUtc == null || !start.isBefore(recordFromUtc)
                || !recordFromUtc.isBefore(end)) {
                return addIntakeStats(start, 0.0, minutes);
            }

            // 先扣掉窗前用量，再记录本窗用量，保持原时间段的整分钟截断。
            long priorMinutes = ChronoUnit.MINUTES.between(start, recordFromUtc);
            return (priorMinutes > 0 && addIntakeStats(start, 0.0, priorMinutes))
                || addIntakeStats(recordFromUtc, 0.0, minutes - priorMinutes);
        }

        // 非持续用药：intakeMl > 0, intakeMinutes == 0，actionUtc可以是非整点
        // 持续用药：intakeMl == 0, 0 < intakeMinutes <= 60，actionUtc需要是整点
        public Boolean addIntakeStats(
            LocalDateTime actionUtc, Double intakeMl, Long intakeMinutes
        ) {
            if (intakeMl < 0 || intakeMinutes < 0) {
                log.error("Invalid intakeMl: {}, intakeMinutes: {}", intakeMl, intakeMinutes);
                return false;
            }
            Double consumedMl = 0.0;
            if (intakeMinutes > 0) {
                consumedMl = Math.min((intakeMinutes / 60.0) * mlPerHour, leftMl);
            } else if (intakeMl > 0) {
                Double roughLeftMl = leftMl - intakeMl;
                if (roughLeftMl < -Consts.EPS) {
                    log.error("Invalid intake: {}, leftMl: {}", intakeMl, leftMl);
                }
                if (roughLeftMl < Consts.EPS) consumedMl = leftMl;
                else consumedMl = intakeMl;
            }

            if (recordFromUtc == null || !actionUtc.isBefore(recordFromUtc)) {
                LocalDateTime hourUtc = actionUtc.truncatedTo(ChronoUnit.HOURS);
                intakeMap.put(hourUtc, intakeMap.getOrDefault(hourUtc, 0.0) + consumedMl);
            }
            leftMl -= consumedMl;
            if (leftMl > Consts.EPS) return false;

            if (intakeMinutes > 0) {
                finishTime = actionUtc.plusMinutes(Math.round(consumedMl / mlPerHour * 60));
            } else {
                finishTime = actionUtc;
            }
            mlPerHour = 0.0;

            return true;
        }

        public void complete(LocalDateTime completeTime, Double consumedMl) {
            if (consumedMl > Consts.EPS) addIntakeStats(completeTime, consumedMl, 0L);
            if (finishTime == null) finishTime = completeTime;
            mlPerHour = 0.0;
        }

        public void pause(LocalDateTime pauseTime, Boolean isLastAction) {
            if (finishTime == null && isLastAction) finishTime = pauseTime;
            mlPerHour = 0.0;
        }

        public FluidIntakePB composeFluidIntake() {
            List<FluidIntakePB.IntakeRecord> intakeRecords = intakeMap.entrySet().stream()
                .map(entry -> FluidIntakePB.IntakeRecord.newBuilder()
                    .setMl(entry.getValue())
                    .setMlStr(String.format("%.2f", entry.getValue()))
                    .setTimeIso8601(TimeUtils.toIso8601String(entry.getKey(), ZONE_ID))
                    .build()
                )
                .sorted(Comparator.comparing(FluidIntakePB.IntakeRecord::getTimeIso8601))
                .toList();

            return FluidIntakePB.newBuilder()
                .setTotalMl(totalMl)
                .addAllIntakeRecord(intakeRecords)
                .setRemainingIntake(
                    FluidIntakePB.IntakeRecord.newBuilder()
                        .setMl(leftMl)
                        .setMlStr(String.format("%.2f", leftMl))
                        .setTimeIso8601(TimeUtils.toIso8601String(
                            finishTime != null ? finishTime : calcTimeUtc, ZONE_ID
                        ))
                        .build()
                )
                .setEstimatedCompletionTimeIso8601(estimatedFinishTime == null ? "" :
                    TimeUtils.toIso8601String(estimatedFinishTime, ZONE_ID)
                )
                .build();
        }

        private final LocalDateTime recordFromUtc;
        String ZONE_ID;
        Double totalMl;
        LocalDateTime calcTimeUtc;
        public Map<LocalDateTime, Double> intakeMap;

        // leftMl影响的相关变量
        Double leftMl;
        LocalDateTime finishTime;
        Double mlPerHour;  // 只对持续用药有效，表示最后一个有效动作后对应的速度
        public LocalDateTime estimatedFinishTime;
    }
}
