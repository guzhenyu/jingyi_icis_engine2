package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.OrderFrequencySchedule;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 在患者护嘱锁内补齐查询窗口中的缺失时点。 */
@Component
class NursingOrderScheduler {
    NursingOrderScheduler(
        ProtoConfig protoConfig, MedicationFrequencyReader frequencyReader,
        NursingExecutionRecordRepository recordRepo
    ) {
        this.zoneId = protoConfig.getConfig().getZoneId();
        this.frequencyReader = frequencyReader;
        this.recordRepo = recordRepo;
    }

    void fillMissing(
        String accountId, List<NursingOrder> orders, ShiftSettingsPB shiftSettings,
        LocalDateTime startUtc, LocalDateTime endExclusiveUtc,
        /* OUT */ Map<Long, List<NursingExecutionRecord>> recordsByOrder
    ) {
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        Map<String, Optional<MedicationFrequencySpec>> specsByCode = new HashMap<>();
        List<NursingExecutionRecord> missing = new ArrayList<>();
        for (NursingOrder order : orders) {
            LocalDateTime orderTimeUtc = order.getOrderTime();
            LocalDateTime stopTimeUtc = order.getStopTime();
            LocalDateTime eligibleStartUtc =
                orderTimeUtc.isAfter(startUtc) ? orderTimeUtc : startUtc;
            LocalDateTime eligibleEndExclusiveUtc =
                stopTimeUtc != null && stopTimeUtc.isBefore(endExclusiveUtc)
                    ? stopTimeUtc : endExclusiveUtc;
            if (!eligibleStartUtc.isBefore(eligibleEndExclusiveUtc)) continue;

            MedicationFrequencySpec frequency = specsByCode.computeIfAbsent(
                order.getMedicationFreqCode(), frequencyReader::findSchedulingSpec
            ).orElse(null);
            boolean longTerm = order.getDurationType() == NursingOrderEnums.DURATION_LONG_TERM;
            List<LocalDateTime> planTimes = longTerm
                ? longTermPlanTimes(order, shiftSettings, frequency,
                    eligibleStartUtc, eligibleEndExclusiveUtc)
                : oneTimePlanTimes(orderTimeUtc, frequency);

            // 软删记录仍占据原时点，刷新不能重新生成。
            Set<LocalDateTime> occupied = new HashSet<>();
            List<NursingExecutionRecord> existing =
                recordsByOrder.getOrDefault(order.getId(), List.of());
            for (NursingExecutionRecord record : existing) {
                occupied.add(record.getPlanTime());
            }
            for (LocalDateTime planTimeUtc : planTimes) {
                if (planTimeUtc.isBefore(eligibleStartUtc)
                    || !planTimeUtc.isBefore(eligibleEndExclusiveUtc)
                    || !occupied.add(planTimeUtc)) continue;
                missing.add(NursingExecutionRecord.builder()
                    .pid(order.getPid())
                    .nursingOrderId(order.getId())
                    .planTime(planTimeUtc)
                    .isDeleted(false)
                    .modifiedBy(accountId)
                    .modifiedAt(nowUtc)
                    .build());
            }
        }
        if (missing.isEmpty()) return;
        for (NursingExecutionRecord record : recordRepo.saveAll(missing)) {
            recordsByOrder.computeIfAbsent(record.getNursingOrderId(), id -> new ArrayList<>())
                .add(record);
        }
    }

    private List<LocalDateTime> oneTimePlanTimes(
        LocalDateTime orderTimeUtc, MedicationFrequencySpec frequency
    ) {
        if (frequency == null) return List.of(orderTimeUtc);

        // 按开立的本地日期计算，可补排下一班的时点。
        LocalDateTime orderTimeLocal = TimeUtils.getLocalDateTimeFromUtc(orderTimeUtc, zoneId);
        List<LocalDateTime> planTimes = new ArrayList<>();
        for (MedicationFrequencySpec.Time time : frequency.getTimeList()) {
            LocalDateTime planTimeLocal =
                orderTimeLocal.withHour(time.getHour()).withMinute(time.getMinute());
            planTimes.add(TimeUtils.getUtcFromLocalDateTime(planTimeLocal, zoneId));
        }
        return planTimes;
    }

    private List<LocalDateTime> longTermPlanTimes(
        NursingOrder order, ShiftSettingsPB shiftSettings, MedicationFrequencySpec frequency,
        LocalDateTime startUtc, LocalDateTime endExclusiveUtc
    ) {
        List<LocalDateTime> shiftStarts = ShiftDayResolver.listShiftDayStartsUtc(
            shiftSettings, startUtc, endExclusiveUtc.minusNanos(1), zoneId);
        int intervalDays = frequency == null ? 0 : frequency.getByInterval().getIntervalDays();
        // 沿用间隔护嘱的日期判定，参考本次写入前的记录。
        LocalDateTime lastPlanTimeUtc = intervalDays <= 0 ? null
            : recordRepo.findLatestValidRecord(order.getId())
                .map(NursingExecutionRecord::getPlanTime).orElse(null);

        List<LocalDateTime> planTimes = new ArrayList<>();
        for (LocalDateTime shiftStartUtc : shiftStarts) {
            if (frequency == null) {
                LocalDateTime orderTimeUtc = order.getOrderTime();
                planTimes.add(shiftStartUtc.withHour(orderTimeUtc.getHour())
                    .withMinute(orderTimeUtc.getMinute()));
            } else if (matchesShiftDay(frequency, shiftStartUtc, lastPlanTimeUtc, intervalDays)) {
                // 隔日频次保留旧算法选中的最后一个班次日。
                if (intervalDays > 0) planTimes.clear();
                planTimes.addAll(OrderFrequencySchedule.getPlanTimesUtc(
                    shiftStartUtc, zoneId, frequency));
            }
        }
        return planTimes;
    }

    private static boolean matchesShiftDay(
        MedicationFrequencySpec frequency, LocalDateTime shiftStartUtc,
        LocalDateTime lastPlanTimeUtc, int intervalDays
    ) {
        return switch (frequency.getSpecTypeCase()) {
            case BY_WEEK -> frequency.getByWeek().getDayOfWeekList()
                .contains(shiftStartUtc.getDayOfWeek().getValue());
            case BY_INTERVAL -> lastPlanTimeUtc == null
                || Duration.between(lastPlanTimeUtc, shiftStartUtc).toDays()
                    % (intervalDays + 1L) == 0;
            case SPECTYPE_NOT_SET -> false;
        };
    }

    private final String zoneId;
    private final MedicationFrequencyReader frequencyReader;
    private final NursingExecutionRecordRepository recordRepo;
}
