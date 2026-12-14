package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationRateCalculationPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayActionPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationIntakeHourPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationIntakeHoursPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationRunningSpanPB;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.execution.MedicationRunningTimeline;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeCalculator;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

final class MedicationExecutionDayMapper {
    private MedicationExecutionDayMapper() {}

    // 动作由读取方按实际发生时间和 ID 升序提供。
    static Optional<MedicationExecutionDayEntryPB> toEntry(
        MedicationExecutionRecord record, MedicationOrderGroup orderGroup,
        List<MedicationExecutionAction> actions,
        Map<LocalDateTime, Double> legacyHours,
        LocalDateTime startUtc, LocalDateTime endUtc, LocalDateTime snapshotAt
    ) {
        List<MedicationExecutionAction> observed = actions.stream()
            .takeWhile(action -> !action.getCreatedAt().isAfter(snapshotAt)).toList();
        List<MedicationExecutionDayActionPB> dayActions = observed.stream()
            .filter(action -> inWindow(action.getCreatedAt(), startUtc, endUtc))
            .map(MedicationExecutionDayMapper::toAction).toList();

        LocalDateTime observedEnd = endUtc.isBefore(snapshotAt) ? endUtc : snapshotAt;
        Boolean continuous = record.getIsContinuous();
        List<MedicationRunningSpanPB> spans =
            runningSpans(observed, continuous, startUtc, observedEnd);

        MedicationDosageGroupPB dosage =
            ProtoUtils.decodeDosageGroup(record.getMedicationDosageGroup());
        if ((dosage == null || dosage.getMdCount() == 0) && orderGroup != null) {
            dosage = ProtoUtils.decodeDosageGroup(orderGroup.getMedicationDosageGroup());
        }
        Map<LocalDateTime, Double> hours = Map.of();
        if (observed.isEmpty()) {
            hours = legacyHours;
        } else if (dosage != null && dosage.getMdCount() > 0) {
            hours = MedicationIntakeCalculator.calculateHours(
                isContinuousIntake(continuous, observed, endUtc),
                dosage, observed, startUtc, endUtc, snapshotAt);
        }
        MedicationIntakeHoursPB.Builder hourlyIntake = MedicationIntakeHoursPB.newBuilder();
        hours.entrySet().stream()
            .filter(item -> Double.isFinite(item.getValue()) && item.getValue() >= 0)
            .sorted(Map.Entry.comparingByKey())
            .forEach(item -> hourlyIntake.addHour(MedicationIntakeHourPB.newBuilder()
                .setHourStartIso8601(iso8601(item.getKey()))
                .setIntakeMl(item.getValue())));

        // 老数据可只有执行记录的实记时间，仍保留发生当天的事实。
        LocalDateTime actualStart = record.getStartTime();
        LocalDateTime actualEnd = record.getEndTime();
        boolean hasStoredEvent = observed.isEmpty()
            && (occurredInWindow(actualStart, startUtc, endUtc, snapshotAt)
                || occurredInWindow(actualEnd, startUtc, endUtc, snapshotAt));
        if (dayActions.isEmpty() && spans.isEmpty() && !hasStoredEvent
            && hourlyIntake.getHourCount() == 0) return Optional.empty();
        if (!observed.isEmpty()) {
            actualStart = observed.getFirst().getCreatedAt();
            MedicationExecutionAction last = observed.getLast();
            actualEnd = last.getActionType() == ACTION_TYPE_COMPLETE ? last.getCreatedAt() : null;
        }

        String routeName = record.getAdministrationRouteName();
        if (StrUtils.isBlank(routeName) && orderGroup != null) {
            routeName = orderGroup.getAdministrationRouteName();
        }
        MedicationExecutionDayEntryPB.Builder entry = MedicationExecutionDayEntryPB.newBuilder()
            .setExecutionId(record.getId())
            .setOrderGroupId(record.getMedicationOrderGroupId())
            .setAdministrationRouteCode(effectiveRouteCode(record, orderGroup))
            .setAdministrationRouteName(routeName)
            .addAllAction(dayActions)
            .addAllRunningSpan(spans)
            .setHourlyIntake(hourlyIntake);
        if (actualStart != null && !actualStart.isAfter(snapshotAt)) {
            entry.setStartTimeIso8601(iso8601(actualStart));
        }
        if (actualEnd != null && !actualEnd.isAfter(snapshotAt)) {
            entry.setEndTimeIso8601(iso8601(actualEnd));
        }
        if (continuous != null) entry.setIsContinuous(continuous);
        if (dosage != null && !dosage.equals(MedicationDosageGroupPB.getDefaultInstance())) {
            entry.setEffectiveDosageGroup(dosage);
        }
        return Optional.of(entry.build());
    }

    private static boolean isContinuousIntake(
        Boolean storedContinuous, List<MedicationExecutionAction> actions, LocalDateTime endUtc
    ) {
        if (storedContinuous != null) return storedContinuous;
        // 老记录缺失标志时，由已经发生的输注动作判断给药类型。
        return actions.stream().takeWhile(action -> action.getCreatedAt().isBefore(endUtc))
            .anyMatch(action -> switch (action.getActionType()) {
                case ACTION_TYPE_START, ACTION_TYPE_PAUSE, ACTION_TYPE_RESUME,
                    ACTION_TYPE_ADJUST_SPEED -> true;
                default -> false;
            });
    }

    private static String effectiveRouteCode(
        MedicationExecutionRecord record, MedicationOrderGroup orderGroup
    ) {
        String routeCode = record.getAdministrationRouteCode();
        return StrUtils.isBlank(routeCode) && orderGroup != null
            ? orderGroup.getAdministrationRouteCode() : routeCode;
    }

    private static boolean occurredInWindow(
        LocalDateTime time, LocalDateTime start, LocalDateTime end, LocalDateTime snapshotAt
    ) {
        return time != null && !time.isAfter(snapshotAt) && inWindow(time, start, end);
    }

    private static boolean inWindow(
        LocalDateTime time, LocalDateTime start, LocalDateTime end
    ) {
        return !time.isBefore(start) && time.isBefore(end);
    }

    private static MedicationExecutionDayActionPB toAction(MedicationExecutionAction action) {
        MedicationExecutionDayActionPB.Builder builder = MedicationExecutionDayActionPB.newBuilder()
            .setActionId(action.getId())
            .setActionType(action.getActionType())
            .setActionTimeIso8601(iso8601(action.getCreatedAt()))
            .setOperatorAccountId(action.getCreateAccountId());
        if (action.getAdministrationRate() > 0) {
            builder.setAdministrationRateMlH(action.getAdministrationRate());
        }
        if (action.getIntakeVolMl() > 0) builder.setIntakeMl(action.getIntakeVolMl());
        if (!StrUtils.isBlank(action.getMedicationRate())) {
            MedicationRateCalculationPB rate =
                ProtoUtils.decodeMedicationRateCalculation(action.getMedicationRate());
            if (rate != null) builder.setRateCalculation(rate);
        }
        return builder.build();
    }

    private static List<MedicationRunningSpanPB> runningSpans(
        List<MedicationExecutionAction> actions, Boolean continuous,
        LocalDateTime windowStart, LocalDateTime windowEnd
    ) {
        List<MedicationRunningSpanPB> spans = new ArrayList<>();
        for (MedicationRunningTimeline.Span span
            : MedicationRunningTimeline.runningSpans(actions, continuous, windowEnd)) {
            LocalDateTime clippedStart = span.startUtc().isBefore(windowStart)
                ? windowStart : span.startUtc();
            if (!clippedStart.isBefore(span.endExclusiveUtc())) continue;
            MedicationRunningSpanPB.Builder builder = MedicationRunningSpanPB.newBuilder()
                .setStartTimeIso8601(iso8601(clippedStart))
                .setEndTimeIso8601(iso8601(span.endExclusiveUtc()));
            if (span.rateMlh() != null) builder.setAdministrationRateMlH(span.rateMlh());
            spans.add(builder.build());
        }
        return spans;
    }

    private static String iso8601(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }
}
