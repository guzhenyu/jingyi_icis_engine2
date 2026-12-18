package com.jingyicare.jingyi_icis_engine.service.orders.medication.group;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionActionRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.execution.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.OrderFrequencySchedule;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.BalanceRange;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationOrderScheduler {
    public MedicationOrderScheduler(
        ConfigProtoService protoService,
        MedicationOrderEnums orderEnums,
        MedicationFrequencyReader frequencyReader,
        MedicationIntakeService medicationIntakeService,
        MedicationExecutionRecordRepository medExeRecordRepo,
        MedicationExecutionActionRepository medExeActionRepo,
        MedicationSnapshotChanges snapshotChanges
    ) {
        this.ZONE_ID = protoService.getConfig().getZoneId();
        this.orderEnums = orderEnums;

        this.frequencyReader = frequencyReader;
        this.medicationIntakeService = medicationIntakeService;
        this.medExeRecordRepo = medExeRecordRepo;
        this.medExeActionRepo = medExeActionRepo;
        this.snapshotChanges = snapshotChanges;
    }

    public List<List<MedicationExecutionRecord>> retrieveExeRecords(
        Boolean patientInIcu, ShiftSettingsPB shiftSettings,
        MedOrderGroupSettingsPB medOrdGroupSettings,
        String accountId, List<MedicationOrderGroup> medOrdGroups,
        LocalDateTime retrieveUtcTime, LocalDateTime dischargeTime
    ) {
        List<List<MedicationExecutionRecord>> recordsList = new ArrayList<>();
        for (MedicationOrderGroup medOrdGroup : medOrdGroups) {
            recordsList.add(retrieveExeRecords(
                patientInIcu, shiftSettings, medOrdGroupSettings, accountId,
                medOrdGroup, retrieveUtcTime, dischargeTime
            ));
        }
        return recordsList;
    }

    public List<MedicationExecutionRecord> retrieveExeRecords(
        Boolean patientInIcu, ShiftSettingsPB shiftSettings,
        MedOrderGroupSettingsPB medOrdGroupSettings,
        String accountId, MedicationOrderGroup medOrdGroup,
        LocalDateTime retrieveUtcTime, LocalDateTime dischargeTime
    ) {
        return retrieveExeRecords(
            patientInIcu, shiftSettings, medOrdGroupSettings, accountId,
            medOrdGroup, false, retrieveUtcTime, dischargeTime
        );
    }

    // 由调用方持患者用药锁。已有记录时按取消或停止状态清理，否则生成班日排程。
    public List<MedicationExecutionRecord> retrieveExeRecords(
        Boolean patientInIcu, ShiftSettingsPB shiftSettings,
        MedOrderGroupSettingsPB medOrdGroupSettings,
        String accountId, MedicationOrderGroup medOrdGroup, Boolean isPersonalMedications,
        LocalDateTime retrieveUtcTime, LocalDateTime dischargeTime
    ) {
        final LocalDateTime retrieveShiftTime = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, retrieveUtcTime, ZONE_ID);

        // 不允许分解未来的医嘱
        final LocalDateTime curUtcTime = TimeUtils.getNowUtc();
        final LocalDateTime curShiftTime = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, curUtcTime, ZONE_ID);
        if (retrieveShiftTime.isAfter(curShiftTime)) return new ArrayList<>();

        // 补录没有 HIS 分组 ID，被覆盖版本也只读取本组的执行记录。
        final int durationType = normalizeDurationType(medOrdGroup.getOrderDurationType());
        final boolean fromManual = medOrdGroup.isFromManual();
        final boolean superseded = medOrdGroup.isSuperseded();
        final LocalDateTime queryStartUtc = TimeUtils.getUtcFromLocalDateTime(
            retrieveShiftTime, ZONE_ID);
        final LocalDateTime queryEndUtc = queryStartUtc.plusDays(1);
        final Long patientId = medOrdGroup.getPatientId();
        List<MedicationExecutionRecord> records = fromManual || superseded
            ? medExeRecordRepo.findByPatientAndGroupIdAndTimeRange(
                patientId, medOrdGroup.getId(), queryStartUtc, queryEndUtc)
            : medExeRecordRepo.findByPatientAndHisGroupIdAndTimeRange(
                patientId, medOrdGroup.getGroupId(), queryStartUtc, queryEndUtc);
        if (superseded) {
            return records.stream().filter(record -> !record.getIsDeleted()).toList();
        }

        final boolean isCanceled = normalizeValidity(medOrdGroup.getOrderValidity())
            == VALIDITY_CANCELED;
        final LocalDateTime stopUtcTime = medOrdGroup.getStopTime();
        final LocalDateTime stopShiftTime = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, stopUtcTime, ZONE_ID);
        final String orderDosageGroupDisplayName =
            ProtoUtils.decodeDosageGroup(medOrdGroup.getMedicationDosageGroup()).getDisplayName();
        // 停止、取消仍可清理无动作但保留旧实记时间的记录。
        Set<Long> previouslyVisible = records.stream()
            .filter(record -> !record.getIsDeleted()
                && (record.getStartTime() != null || record.getEndTime() != null))
            .map(MedicationExecutionRecord::getId).collect(Collectors.toSet());
        clearCanceledAndStoppedRecords(
            records, durationType, fromManual, isCanceled, stopUtcTime, stopShiftTime,
            medOrdGroupSettings, accountId, curUtcTime, retrieveShiftTime,
            orderDosageGroupDisplayName);
        List<MedicationExecutionRecord> deletedRecords =
            records.stream().filter(record -> record.getIsDeleted()).collect(Collectors.toList());
        medExeRecordRepo.saveAll(deletedRecords);
        List<MedicationExecutionRecord> removedRecords = deletedRecords.stream()
            .filter(record -> previouslyVisible.contains(record.getId())).toList();
        removedRecords.forEach(snapshotChanges::markReportChanged);
        List<BalanceRange> removed = removedRecords.stream()
            .flatMap(record -> MedicationSnapshotChanges.storedTimes(record, curUtcTime).stream())
            .toList();
        snapshotChanges.markChanged(patientId, curUtcTime, removed, List.of());

        if (!records.isEmpty() || !patientInIcu) {
            List<MedicationExecutionRecord> activeRecords = records.stream()
                .filter(record -> !record.getIsDeleted())
                .collect(Collectors.toList());
            return activeRecords;
        }

        // 生成执行记录
        String frequencyCode = medOrdGroup.getFreqCode();
        String onceCode = MedicationFrequencyReader.resolveOnceCode(medOrdGroupSettings);
        MedicationFrequencySpec freqSpec =
            MedicationFrequencyReader.isOnceCode(frequencyCode, onceCode) ? null
                : frequencyReader.findSchedulingSpec(frequencyCode).orElse(null);
        final LocalDateTime cancelShiftTime = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, medOrdGroup.getCancelTime(), ZONE_ID);
        final LocalDateTime orderUtcTime = medOrdGroup.getOrderTime();
        final LocalDateTime orderShiftTime = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, orderUtcTime, ZONE_ID);
        final LocalDateTime planTime =
            TimeUtils.getLocalDateTimeFromUtc(medOrdGroup.getPlanTime(), ZONE_ID);
        List<LocalDateTime> exeTimeList = getExeTimeList(
            durationType, fromManual, isCanceled, cancelShiftTime, stopShiftTime, orderShiftTime,
            planTime, freqSpec, curShiftTime, retrieveShiftTime
        );
        if (dischargeTime != null) {
            LocalDateTime dischargeTimeLocal =
                TimeUtils.getLocalDateTimeFromUtc(dischargeTime, ZONE_ID);
            exeTimeList = exeTimeList.stream()
                .filter(exeTime -> !exeTime.isAfter(dischargeTimeLocal))
                .collect(Collectors.toList());
        }

        final Long medGroupId = medOrdGroup.getId();
        final String hisGroupId = medOrdGroup.getGroupId();
        final AdministrationRoute route = medicationIntakeService.getRoute(medOrdGroup, null);

        // 过滤已存在的执行时间
        Set<LocalDateTime> existingExeTimes = medExeRecordRepo
            .findByPatientIdAndMedicationOrderGroupId(patientId, medGroupId).stream()
            .map(MedicationExecutionRecord::getPlanTime)
            .collect(Collectors.toSet());
        exeTimeList = exeTimeList.stream()
            .filter(exeTime -> !existingExeTimes.contains(
                TimeUtils.getUtcFromLocalDateTime(exeTime, ZONE_ID)
            ))
            .collect(Collectors.toList());
        if (exeTimeList.isEmpty()) return new ArrayList<>();

        records = exeTimeList.stream()
            .map(exeTime -> createExecutionRecord(
                medOrdGroup, route, isPersonalMedications,
                TimeUtils.getUtcFromLocalDateTime(exeTime, ZONE_ID), accountId, curUtcTime,
                medOrdGroupSettings
            ))
            .collect(Collectors.toList());

        final Integer firstDayExeCount = medOrdGroup.getFirstDayExeCount();
        boolean retrieveDayQualified = isRetrieveDayQualified(
            patientId, hisGroupId, freqSpec, retrieveShiftTime, shiftSettings
        );
        if (retrieveShiftTime.isEqual(orderShiftTime)) {
            if (!fromManual) {
                tuneOrderDayExeRecords(
                    records, durationType, firstDayExeCount, orderUtcTime, medOrdGroupSettings,
                    accountId, curUtcTime, orderDosageGroupDisplayName
                );
            }
            if (!retrieveDayQualified) {
                deleteRecords(
                    records, accountId, curUtcTime,
                    orderEnums.DELETE_REASON_MANUALLY,
                    orderDosageGroupDisplayName,
                    record -> true);
            }
        } else {
            // 非首日逻辑
            if (!retrieveDayQualified) return new ArrayList<>();
        }

        clearCanceledAndStoppedRecords(
            records, durationType, fromManual, isCanceled, stopUtcTime, stopShiftTime,
            medOrdGroupSettings, accountId, curUtcTime, retrieveShiftTime,
            orderDosageGroupDisplayName);

        return medExeRecordRepo.saveAll(records).stream()
            .filter(record -> !record.getIsDeleted())
            .collect(Collectors.toList());
    }

    private List<LocalDateTime> getExeTimeList(
        int durationType, boolean fromManual, boolean isCanceled,
        LocalDateTime cancelShiftTime, LocalDateTime stopShiftTime,
        LocalDateTime orderShiftTime, LocalDateTime planTime,
        MedicationFrequencySpec freqSpec, LocalDateTime curShiftTime,
        LocalDateTime retrieveShiftTime
    ) {
        if (durationType == DURATION_ONE_TIME) {
            if (!retrieveShiftTime.isEqual(orderShiftTime)) return new ArrayList<>();
        } else {  // durationType == DURATION_LONG_TERM
            if (isCanceled &&
                (cancelShiftTime == null || retrieveShiftTime.isAfter(cancelShiftTime))
            ) {
                return new ArrayList<>();
            }
            if ((stopShiftTime != null && retrieveShiftTime.isAfter(stopShiftTime)) ||
                retrieveShiftTime.isBefore(orderShiftTime) ||
                retrieveShiftTime.isAfter(curShiftTime)
            ) return new ArrayList<>();
        }

        List<LocalDateTime> resTimeList = new ArrayList<>();
        if (freqSpec == null) {
            resTimeList = new ArrayList<>(List.of(durationType == DURATION_ONE_TIME && !fromManual
                ? planTime
                : retrieveShiftTime.withHour(planTime.getHour()).withMinute(planTime.getMinute())
            ));
        } else {
            resTimeList = OrderFrequencySchedule.getPlanTimesLocal(retrieveShiftTime, freqSpec);
        }

        return resTimeList;
    }

    private boolean isRetrieveDayQualified(
        Long patientId, String hisGroupId, MedicationFrequencySpec freqSpec,
        LocalDateTime retrieveShiftTime, ShiftSettingsPB shiftSettings
    ) {
        if (freqSpec == null) return true;
        if (freqSpec.getSpecTypeCase() == MedicationFrequencySpec.SpecTypeCase.BY_WEEK) {
            MedicationFrequencySpec.ByWeek byWeek = freqSpec.getByWeek();
            for (int dayOfWeek : byWeek.getDayOfWeekList()) {
                if (dayOfWeek == retrieveShiftTime.getDayOfWeek().getValue()) {
                    return true;
                }
            }
            return false;
        } else if (freqSpec.getSpecTypeCase() == MedicationFrequencySpec.SpecTypeCase.BY_INTERVAL) {
            Optional<MedicationExecutionRecord> latestRecord =
                medExeRecordRepo.findLatestValidRecord(patientId, hisGroupId);
            if (!latestRecord.isPresent()) return true;

            final int intervalDays = freqSpec.getByInterval().getIntervalDays();
            final long days = Duration.between(
                retrieveShiftTime,
                ShiftDayResolver.getShiftDayStartLocal(
                    shiftSettings, latestRecord.get().getPlanTime(), ZONE_ID)
            ).toDays();
            return (days % (intervalDays + 1) == 0);
        }

        // 已知排程类型均已处理。
        log.error("Invalid frequency spec type: {}", ProtoUtils.protoToTxt(freqSpec));
        return true;
    }

    private MedicationExecutionRecord createExecutionRecord(
        MedicationOrderGroup medOrdGroup, AdministrationRoute route,
        boolean isPersonalMedications, LocalDateTime exeUtcTime,
        String accountId, LocalDateTime curUtcTime, MedOrderGroupSettingsPB medOrdGroupSettings
    ) {
        // 执行记录是否需要计算药速
        boolean shouldCalculateMedRate = true;
        MedicationDosageGroupPB medDosageGroupPb =
            ProtoUtils.decodeDosageGroup(medOrdGroup.getMedicationDosageGroup());
        if (medDosageGroupPb != null) {
            boolean medFlag = false;
            for (MedicationDosagePB mdPb : medDosageGroupPb.getMdList()) {
                if (mdPb.getShouldCalculateRate()) {
                    medFlag = true;
                    break;
                }
            }
            if (!medFlag) shouldCalculateMedRate = false;
        }
        if (medOrdGroupSettings == null || !medOrdGroupSettings.getEnableMedicationSpeed()) {
            shouldCalculateMedRate = false;
        }

        MedicationExecutionRecord record = MedicationExecutionRecord.builder()
            .medicationOrderGroupId(medOrdGroup.getId())
            .hisOrderGroupId(medOrdGroup.getGroupId())
            .patientId(medOrdGroup.getPatientId())
            .planTime(exeUtcTime)
            .administrationRouteCode(route == null ? null : route.getCode())
            .administrationRouteName(route == null ? null : route.getName())
            .isContinuous(route == null ? null : route.getIsContinuous())
            .isPersonalMedications(isPersonalMedications)
            .shouldCalculateRate(shouldCalculateMedRate)
            .isDeleted(false)
            .userTouched(false)
            .createAccountId(accountId)
            .createdAt(curUtcTime)
            .build();
        record.setShouldCalculateRate(
            shouldCalculateMedRate(medOrdGroupSettings, medOrdGroup, record, route));
        return record;
    }

    private boolean shouldCalculateMedRate(
        MedOrderGroupSettingsPB medOrdGroupSettings,
        MedicationOrderGroup medOrdGroup,
        MedicationExecutionRecord exeRec,
        AdministrationRoute route
    ) {
        if (medOrdGroupSettings == null || !medOrdGroupSettings.getEnableMedicationSpeed()) {
            return false;
        }

        MedicationDosageGroupPB dosageGroupPb =
            medicationIntakeService.getDosageGroupPB(medOrdGroup, exeRec);
        boolean containsRateFlag = dosageGroupPb != null && dosageGroupPb.getMdList().stream()
            .anyMatch(MedicationDosagePB::getShouldCalculateRate);
        if (!containsRateFlag) return false;

        AdministrationRoute targetRoute = route == null
            ? medicationIntakeService.getRoute(medOrdGroup, exeRec) : route;
        return targetRoute != null && targetRoute.getGroupId() != null &&
            targetRoute.getGroupId().equals(ADMINISTRATION_ROUTE_GROUP_INFUSION_PUMP);
    }

    private void deleteRecords(
        List<MedicationExecutionRecord> records,
        String accountId, LocalDateTime delUtcTime, String reason,
        String orderDosageGroupDisplayName,
        Predicate<MedicationExecutionRecord> filter
    ) {
        records.forEach(record -> {
            if (filter.test(record)) {
                MedicationExecutionStore.markRecordDeleted(
                    accountId, delUtcTime, reason, orderDosageGroupDisplayName, record);
            }
        });
    }

    // 下嘱日/首日 特殊处理
    private void tuneOrderDayExeRecords(
        List<MedicationExecutionRecord> records,
        Integer durationType, Integer firstDayExeCount, LocalDateTime orderUtcTime,
        MedOrderGroupSettingsPB setting, String accountId, LocalDateTime curUtcTime,
        String orderDosageGroupDisplayName
    ) {
        if (durationType == DURATION_LONG_TERM && setting.getOmitFirstDayOrderExecution()) {
            deleteRecords(records, accountId, curUtcTime, orderEnums.DELETE_REASON_MANUALLY,
                orderDosageGroupDisplayName, record -> true);
            return;
        }

        final boolean checkOrderTime = (durationType == DURATION_LONG_TERM)
                ? setting.getCheckOrderTimeForLongTermExecution()
                : setting.getCheckOrderTimeForOneTimeExecution();
        if (firstDayExeCount != null && firstDayExeCount > 0) {
            deleteRecords(
                records.subList(0, Math.max(0, records.size() - firstDayExeCount)),
                accountId, curUtcTime, orderEnums.DELETE_REASON_MANUALLY,
                orderDosageGroupDisplayName, record -> true);
        } else if (checkOrderTime) {
            deleteRecords(
                records, accountId, curUtcTime, orderEnums.DELETE_REASON_MANUALLY,
                orderDosageGroupDisplayName,
                record -> record.getPlanTime().isBefore(orderUtcTime));
        }

        if (setting.getForceGenerateExecutionOrderDay1() && !records.isEmpty()) {
            MedicationExecutionRecord record = records.get(records.size() - 1);
            record.setMedicationDosageGroup(null);
            record.setIsDeleted(false);
            record.setDeleteAccountId(null);
            record.setDeleteTime(null);
            record.setDeleteReason(null);
        }
    }

    private void clearCanceledAndStoppedRecords(
        List<MedicationExecutionRecord> records, int durationType, boolean fromManual,
        boolean isCanceled, LocalDateTime stopUtcTime, LocalDateTime stopShiftTime,
        MedOrderGroupSettingsPB setting, String accountId, LocalDateTime curUtcTime,
        LocalDateTime retrieveShiftTime, String orderDosageGroupDisplayName
    ) {
        if (records == null || records.isEmpty()) return;

        // 已有动作的执行记录保留。
        List<Long> recordIds = records.stream().map(MedicationExecutionRecord::getId).toList();
        Set<Long> recordIdsWithActions = medExeActionRepo
            .findByMedicationExecutionRecordIdInAndIsDeletedFalse(recordIds).stream()
            .map(MedicationExecutionAction::getMedicationExecutionRecordId)
            .collect(Collectors.toSet());
        records = records.stream()
            .filter(record -> !recordIdsWithActions.contains(record.getId()))
            .collect(Collectors.toList());

        // 医嘱取消
        if (isCanceled) {
            deleteRecords(records, accountId, curUtcTime, orderEnums.DELETE_REASON_CANCELED,
                orderDosageGroupDisplayName, record -> !record.getUserTouched());
            return;
        }

        if (stopUtcTime == null) return;
        // 医嘱停止
        if (retrieveShiftTime.isBefore(stopShiftTime)) return;
        if (retrieveShiftTime.isAfter(stopShiftTime)) {
            deleteRecords(records, accountId, curUtcTime, orderEnums.DELETE_REASON_STOPPED,
                orderDosageGroupDisplayName, record -> !record.getUserTouched());
            return;
        }

        if (durationType == DURATION_ONE_TIME && !fromManual) {
            final Integer strategy = setting.getOneTimeExecutionStopStrategy();
            if (strategy == ONE_TIME_EXECUTION_STOP_STRATEGY_DELETE_ALL) {
                deleteRecords(records, accountId, curUtcTime, orderEnums.DELETE_REASON_STOPPED,
                    orderDosageGroupDisplayName, record -> !record.getUserTouched());
            } else if (strategy == ONE_TIME_EXECUTION_STOP_STRATEGY_DELETE_AFTER) {
                deleteRecords(records, accountId, curUtcTime, orderEnums.DELETE_REASON_STOPPED,
                    orderDosageGroupDisplayName, record -> !record.getUserTouched()
                        && record.getPlanTime().isAfter(stopUtcTime));
            }
            // 忽略停止的策略保留临时医嘱执行记录。
        } else if (durationType == DURATION_LONG_TERM) { // 长期医嘱
            deleteRecords(records, accountId, curUtcTime, orderEnums.DELETE_REASON_STOPPED,
                orderDosageGroupDisplayName, record -> !record.getUserTouched()
                    && record.getPlanTime().isAfter(stopUtcTime));
        } else {
            log.error("补录医嘱不应该有停止时间");
        }
    }

    private final String ZONE_ID;
    private final MedicationOrderEnums orderEnums;

    private final MedicationFrequencyReader frequencyReader;
    private final MedicationIntakeService medicationIntakeService;
    private final MedicationExecutionRecordRepository medExeRecordRepo;
    private final MedicationExecutionActionRepository medExeActionRepo;
    private final MedicationSnapshotChanges snapshotChanges;
}
