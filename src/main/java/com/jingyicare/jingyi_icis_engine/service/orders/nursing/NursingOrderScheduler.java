package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

/** 在护嘱详情入口持有的患者锁和事务内沿用既有排程逻辑。 */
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

    Map<Long, List<NursingExecutionRecord>> schedule(
        String accountId, List<NursingOrder> orders, ShiftSettingsPB shiftSettings,
        LocalDateTime startUtc, LocalDateTime endUtc, boolean inIcu
    ) {
        LocalDateTime nowUtc = TimeUtils.getNowUtc();

        Map<Long, List<NursingExecutionRecord>> recordMap = new HashMap<>();
        for (NursingOrder order : orders) {
            List<NursingExecutionRecord> records = new ArrayList<>();
            MedicationFrequencySpec frequency =
                frequencyReader.findSchedulingSpec(order.getMedicationFreqCode()).orElse(null);
            List<LocalDateTime> planTimes = getPlanTimes(
                inIcu, shiftSettings, frequency,
                order.getId(), order.getDurationType() == NursingOrderEnums.DURATION_LONG_TERM,
                order.getOrderTime(), order.getStopTime(),
                startUtc, endUtc
            );

            for (LocalDateTime planTimeUtc : planTimes) {
                NursingExecutionRecord record = NursingExecutionRecord.builder()
                    .pid(order.getPid())
                    .nursingOrderId(order.getId())
                    .planTime(planTimeUtc)
                    .isDeleted(false)
                    .modifiedBy(accountId)
                    .modifiedAt(nowUtc)
                    .build();
                record = recordRepo.save(record);
                records.add(record);
            }

            recordMap.put(order.getId(), records);
        }

        return recordMap;
    }

    private List<LocalDateTime> getPlanTimes(
        Boolean inIcu, ShiftSettingsPB shiftSettings, MedicationFrequencySpec freqSpec,
        Long orderId, boolean isLongTermDuration,
        LocalDateTime orderTimeUtc, LocalDateTime stopTimeUtc,
        LocalDateTime queryStartTimeUtc, LocalDateTime queryStopTimeUtc
    ) {
        List<LocalDateTime> exeTimes = new ArrayList<>();

        if (!inIcu) return exeTimes;

        if (!queryStopTimeUtc.isAfter(orderTimeUtc)) {
            return exeTimes;
        }

        if (!isLongTermDuration) {
            // 临时
            if (orderTimeUtc.isBefore(queryStartTimeUtc)) return exeTimes;

            if (freqSpec == null) {
                // 一次频次
                exeTimes.add(orderTimeUtc);
            } else {
                // 多次频次
                for (MedicationFrequencySpec.Time t : freqSpec.getTimeList()) {
                    LocalDateTime planTimeLocal = orderTimeUtc
                        .withHour(t.getHour()).withMinute(t.getMinute());
                    LocalDateTime planTimeUtc =
                        TimeUtils.getUtcFromLocalDateTime(planTimeLocal, zoneId);
                    if (!planTimeUtc.isBefore(queryStartTimeUtc)
                        && planTimeUtc.isBefore(queryStopTimeUtc)) {
                        exeTimes.add(planTimeUtc);
                    }
                }
            }
        } else {
            // 长期
            queryStartTimeUtc = queryStartTimeUtc.isBefore(orderTimeUtc)
                ? orderTimeUtc : queryStartTimeUtc;
            List<LocalDateTime> shiftStartUtcList = ShiftDayResolver.listShiftDayStartsUtc(
                shiftSettings, queryStartTimeUtc, queryStopTimeUtc.minusMinutes(1), zoneId
            );

            for (LocalDateTime shiftStartUtc : shiftStartUtcList) {
                if (stopTimeUtc != null && shiftStartUtc.isAfter(stopTimeUtc)) break;

                if (freqSpec == null) {
                    // 一次频次
                    LocalDateTime planTimeLocal = shiftStartUtc
                        .withHour(orderTimeUtc.getHour())
                        .withMinute(orderTimeUtc.getMinute());
                    exeTimes.add(planTimeLocal);
                } else {
                    // 检查日期是否符合
                    boolean dateQualified = false;
                    if (freqSpec.getSpecTypeCase()
                        == MedicationFrequencySpec.SpecTypeCase.BY_WEEK) {
                        MedicationFrequencySpec.ByWeek byWeek = freqSpec.getByWeek();
                        for (int dayOfWeek : byWeek.getDayOfWeekList()) {
                            if (dayOfWeek == shiftStartUtc.getDayOfWeek().getValue()) {
                                dateQualified = true;
                                break;
                            }
                        }
                    } else if (freqSpec.getSpecTypeCase()
                        == MedicationFrequencySpec.SpecTypeCase.BY_INTERVAL) {
                        NursingExecutionRecord lastExeRecord =
                            recordRepo.findLatestValidRecord(orderId).orElse(null);
                        final int intervalDays = freqSpec.getByInterval().getIntervalDays();
                        if (lastExeRecord == null) dateQualified = true;
                        else if (intervalDays <= 0) {
                            dateQualified = true;
                        } else {
                            final long days = Duration.between(
                                lastExeRecord.getPlanTime(), shiftStartUtc
                            ).toDays();
                            dateQualified = (days % (intervalDays + 1) == 0);
                        }
                    }
                    if (!dateQualified) continue;

                    // 添加时点
                    exeTimes = OrderFrequencySchedule.getPlanTimesUtc(
                        shiftStartUtc, zoneId, freqSpec);
                }
            }
        }
        return exeTimes;
    }

    private final String zoneId;
    private final MedicationFrequencyReader frequencyReader;
    private final NursingExecutionRecordRepository recordRepo;
}
