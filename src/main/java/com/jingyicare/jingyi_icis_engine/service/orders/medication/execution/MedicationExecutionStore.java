package com.jingyicare.jingyi_icis_engine.service.orders.medication.execution;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionActionRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationExecutionStore {
    public MedicationExecutionStore(
        ConfigProtoService protoService,
        MedicationOrderEnums orderEnums,
        SettingsStore settingsStore,
        MedicationOrderGroupRepository medOrdGroupRepo,
        MedicationExecutionRecordRepository medExeRecordRepo,
        MedicationExecutionActionRepository medExeActionRepo
    ) {
        this.ZONE_ID = protoService.getConfig().getZoneId();
        this.orderEnums = orderEnums;
        this.settingsStore = settingsStore;
        this.medOrdGroupRepo = medOrdGroupRepo;
        this.medExeRecordRepo = medExeRecordRepo;
        this.medExeActionRepo = medExeActionRepo;
    }

    public MedicationExecutionRecord getExeRecord(Long exeRecordId) {
        Optional<MedicationExecutionRecord> optRecord = medExeRecordRepo.findById(exeRecordId);
        return optRecord.orElse(null);
    }

    public List<MedicationExecutionAction> getExeActions(Long exeRecordId) {
        return medExeActionRepo.findByMedicationExecutionRecordId(exeRecordId);
    }

    public MedicationExecutionAction getExeAction(Long exeActionId) {
        return medExeActionRepo.findById(exeActionId).orElse(null);
    }

    public void deleteExeAction(
        MedicationExecutionAction action, String accountId, LocalDateTime delUtcTime
    ) {
        action.setIsDeleted(true);
        action.setDeleteAccountId(accountId);
        action.setDeleteTime(delUtcTime);
        medExeActionRepo.save(action);
    }

    public void updateExeRecord(MedicationExecutionRecord record) {
        medExeRecordRepo.save(record);
    }

    public void deleteExeRecord(
        MedicationExecutionRecord record, String accountId, LocalDateTime delUtcTime,
        String deleteReason, String orderDosageGroupDisplayName
    ) {
        String reason =
            StrUtils.isBlank(deleteReason) ? orderEnums.DELETE_REASON_MANUALLY : deleteReason;
        markRecordDeleted(accountId, delUtcTime, reason, orderDosageGroupDisplayName, record);
        medExeRecordRepo.save(record);
    }

    public List<MedicationExecutionRecord> getDeletedExeRecords(
        PatientRecord patientRecord, LocalDateTime retrieveUtcTime
    ) {
        final ShiftSettingsPB shiftSettings =
            settingsStore.getShiftSettingsPB(patientRecord.getDeptId());
        final LocalDateTime retrieveShiftTime = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, retrieveUtcTime, ZONE_ID);

        final LocalDateTime queryStartUtc =
            TimeUtils.getUtcFromLocalDateTime(retrieveShiftTime, ZONE_ID);
        return medExeRecordRepo.findDeletedRecordsByPatientIdAndTimeRange(
            patientRecord.getId(), queryStartUtc, queryStartUtc.plusDays(1)
        );
    }

    public List<MedicationExecutionRecord> retrieveExecutionRecordsByPatientId(
        Long patientId, Integer advanceHours, LocalDateTime queryStartUtc, LocalDateTime queryEndUtc
    ) {
        // 查询未开始的执行记录
        LocalDateTime unstartedStartUtc = queryStartUtc.minusHours(advanceHours);
        List<MedicationExecutionRecord> unstartedRecords =
            medExeRecordRepo.findNotStartedRecordsByPatientId(
                patientId, unstartedStartUtc, queryEndUtc);

        // 查询进行中的执行记录
        List<MedicationExecutionRecord> inProgressRecords =
            medExeRecordRepo.findInProgressRecordsByPatientId(
                patientId, queryEndUtc);

        // 查询已完成的执行记录
        List<MedicationExecutionRecord> completedRecords =
            medExeRecordRepo.findCompletedRecordsByPatientId(
                patientId, queryStartUtc, queryEndUtc);

        // 按当前状态顺序合并
        return Stream.of(unstartedRecords, inProgressRecords, completedRecords)
            .flatMap(List::stream)
            .toList();
    }

    public List<MedicationExecutionRecord> retrieveExecutionRecordsByOrderGroupId(
        Long medOrderGroupId, Integer advanceHours, LocalDateTime queryStartUtc,
        LocalDateTime queryEndUtc
    ) {
        // 查询未开始的执行记录
        LocalDateTime unstartedStartUtc = queryStartUtc.minusHours(advanceHours);
        List<MedicationExecutionRecord> unstartedRecords =
            medExeRecordRepo.findNotStartedRecordsByMedicationOrderGroupId(
                medOrderGroupId, unstartedStartUtc, queryEndUtc);

        // 查询进行中的执行记录
        List<MedicationExecutionRecord> inProgressRecords =
            medExeRecordRepo.findInProgressRecordsByMedicationOrderGroupId(
                medOrderGroupId, queryEndUtc);

        // 查询已完成的执行记录
        List<MedicationExecutionRecord> completedRecords =
            medExeRecordRepo.findCompletedRecordsByMedicationOrderGroupId(
                medOrderGroupId, queryStartUtc, queryEndUtc);

        // 按当前状态顺序合并
        return Stream.of(unstartedRecords, inProgressRecords, completedRecords)
            .flatMap(List::stream)
            .toList();
    }

    public List<MedicationOrderGroup> getMedicationOrderGroupsByRecords(
        List<MedicationExecutionRecord> records
    ) {
        Set<Long> groupIds = records.stream()
            .map(MedicationExecutionRecord::getMedicationOrderGroupId)
            .collect(Collectors.toSet());
        List<Long> groupIdList = new ArrayList<>(groupIds);

        List<MedicationOrderGroup> orderGroups = new ArrayList<>();
        for (int i = 0; i < groupIdList.size(); i += QUERY_SET_BATCH_SIZE) {
            int endIdx = Math.min(i + QUERY_SET_BATCH_SIZE, groupIdList.size());
            List<MedicationOrderGroup> subGroups =
                medOrdGroupRepo.findByIds(groupIdList.subList(i, endIdx));
            orderGroups.addAll(subGroups);
        }

        return orderGroups;
    }

    public Map<Long, List<MedicationExecutionAction>> getExeActionsByRecords(
        List<MedicationExecutionRecord> records
    ) {
        Set<Long> recordIds = records.stream()
            .map(MedicationExecutionRecord::getId)
            .collect(Collectors.toSet());
        List<Long> recordIdList = new ArrayList<>(recordIds);

        List<MedicationExecutionAction> actions = new ArrayList<>();
        for (int i = 0; i < recordIdList.size(); i += QUERY_SET_BATCH_SIZE) {
            int endIdx = Math.min(i + QUERY_SET_BATCH_SIZE, recordIdList.size());
            List<MedicationExecutionAction> subActions =
                medExeActionRepo.findByMedicationExecutionRecordIdInAndIsDeletedFalse(
                    recordIdList.subList(i, endIdx)
                );
            actions.addAll(subActions);
        }

        actions.sort(Comparator.comparing(MedicationExecutionAction::getId));
        Map<Long, List<MedicationExecutionAction>> exeActionMap = new HashMap<>();
        for (MedicationExecutionAction action : actions) {
            exeActionMap.computeIfAbsent(
                action.getMedicationExecutionRecordId(), id -> new ArrayList<>()).add(action);
        }
        return exeActionMap;
    }

    public MedicationExecutionAction addExeAction(
        String accountId, String accountName, Long exeRecordId, Integer actionType,
        Double administrationRate, String medicationRate, Double intakeVolMl,
        LocalDateTime createdAtUtc
    ) {
        final String dbgStr = String.format("id = %d; accountId = %s; actionType = %d",
            exeRecordId, accountId, actionType);

        Optional<MedicationExecutionRecord> optExeRecord = medExeRecordRepo.findById(exeRecordId);
        if (!optExeRecord.isPresent()) {
            log.error("MedicationExecutionRecord is not exist: ", dbgStr);
            return null;
        }
        if (!isActionType(actionType)) {
            log.error("Unexpected action type: ", dbgStr);
            return null;
        }
        MedicationExecutionAction action = new MedicationExecutionAction();
        action.setMedicationExecutionRecordId(exeRecordId);
        action.setCreateAccountId(accountId);
        action.setCreateAccountName(accountName);
        action.setCreatedAt(createdAtUtc == null
            ? TimeUtils.roundToMicros(TimeUtils.getNowUtc()) : createdAtUtc);
        action.setActionType(actionType);
        action.setAdministrationRate((administrationRate == null || administrationRate <= 0) ?
            null : administrationRate);
        action.setMedicationRate(medicationRate);
        action.setIntakeVolMl((intakeVolMl == null || intakeVolMl <= 0) ?
            null : intakeVolMl);
        action.setIsDeleted(false);
        action.setModifiedAt(TimeUtils.getNowUtc());

        return medExeActionRepo.save(action);
    }

    public MedicationExecutionAction updateExeAction(MedicationExecutionAction action) {
        if (action == null) return null;
        return medExeActionRepo.save(action);
    }

    // 标记删除字段，由调用方在当前事务中保存。
    public static void markRecordDeleted(
        String accountId, LocalDateTime delUtcTime, String reason,
        String orderDosageGroupDisplayName, /* OUT */ MedicationExecutionRecord record
    ) {
        MedicationDosageGroupPB exeRecDosageGroupPb =
            ProtoUtils.decodeDosageGroup(record.getMedicationDosageGroup());
        if (StrUtils.isBlank(exeRecDosageGroupPb.getDisplayName())) {
            record.setMedicationDosageGroup(ProtoUtils.encodeDosageGroup(
                MedicationDosageGroupPB.newBuilder()
                    .setDisplayName(orderDosageGroupDisplayName).build()));
        }
        record.setIsDeleted(true);
        record.setDeleteAccountId(accountId);
        record.setDeleteTime(delUtcTime);
        record.setDeleteReason(reason);
    }

    private static final int QUERY_SET_BATCH_SIZE = 100;

    private final String ZONE_ID;
    private final MedicationOrderEnums orderEnums;
    private final SettingsStore settingsStore;
    private final MedicationOrderGroupRepository medOrdGroupRepo;
    private final MedicationExecutionRecordRepository medExeRecordRepo;
    private final MedicationExecutionActionRepository medExeActionRepo;
}
