package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.FluidIntakePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationExecutionActionPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationExecutionRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationExecutionRecordViewPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationOrderGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationOrderGroupViewPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetDeletedExeRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationRateCalculationPB;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.execution.MedicationActionRules;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyReader;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
public class MedicationOrderViews {
    public MedicationOrderViews(
        ProtoConfig protoConfig,
        AdministrationReader administrationReader,
        MedicationIntakeService medicationIntake,
        MedicationFrequencyReader frequencyReader
    ) {
        this.zoneId = protoConfig.getConfig().getZoneId();
        this.notStartedText = protoConfig.getConfig().getMedication().getOrderGroupNotStartedTxt();
        this.inProgressText = protoConfig.getConfig().getMedication().getOrderGroupInProgressTxt();
        this.completedText = protoConfig.getConfig().getMedication().getOrderGroupCompletedTxt();
        this.administrationReader = administrationReader;
        this.medicationIntake = medicationIntake;
        this.frequencyReader = frequencyReader;
    }

    public MedicationOrderGroupViewPB composeOrderGroupPB(
        MedicationOrderGroup orderGroup,
        List<MedicationExecutionRecord> exeRecords,
        Map<Long, List<MedicationExecutionAction>> exeActionMap
    ) {
        MedicationOrderGroupViewPB.Builder orderGroupBuilder =
            MedicationOrderGroupViewPB.newBuilder();
        orderGroupBuilder.setRouteGroupId(administrationReader.resolveRouteGroupId(
            orderGroup.getDeptId(), orderGroup.getAdministrationRouteCode()));
        final MedicationOrderGroupPB medOrderGroupPb = toOrderGroupPB(orderGroup);
        orderGroupBuilder.setMedOrderGroup(medOrderGroupPb);

        boolean hasActions = false;
        boolean allCompleted = true;
        for (MedicationExecutionRecord exeRec : exeRecords) {
            Boolean isRouteContinuous = medicationIntake.isRouteContinuous(orderGroup, exeRec);
            List<MedicationExecutionAction> exeActions = exeActionMap.get(exeRec.getId());
            if (exeActions == null) exeActions = List.of();

            hasActions = hasActions || !exeActions.isEmpty();
            allCompleted = allCompleted && exeActions.stream()
                .anyMatch(exeAction ->
                    Objects.equals(exeAction.getActionType(),
                        MedicationOrderEnums.ACTION_TYPE_COMPLETE));

            MedicationDosageGroupPB dosageGroup = medicationIntake
                .getDosageGroupPBOrDefault(exeRec, medOrderGroupPb.getDosageGroup());
            MedicationExecutionRecordViewPB exeRecPb = composeExeRecordPB(
                orderGroup.getAdministrationRouteCode(), orderGroup.getAdministrationRouteName(),
                isRouteContinuous, dosageGroup, exeRec, exeActions
            );
            orderGroupBuilder.addExeRecord(exeRecPb);
        }

        if (!hasActions) orderGroupBuilder.setStatus(notStartedText);
        else if (allCompleted) orderGroupBuilder.setStatus(completedText);
        else orderGroupBuilder.setStatus(inProgressText);

        return orderGroupBuilder.build();
    }

    public MedicationExecutionRecordViewPB composeExeRecordPB(
        String groupAdministrationRouteCode,
        String groupAdministrationRouteName,
        Boolean isRouteContinuous,
        MedicationDosageGroupPB dosageGroupPb,
        MedicationExecutionRecord exeRec,
        List<MedicationExecutionAction> exeActions
    ) {
        MedicationExecutionRecordViewPB.Builder exeRecBuilder =
            MedicationExecutionRecordViewPB.newBuilder();

        MedicationExecutionRecordPB exeRecPb = toExecutionRecordPB(
            exeRec, groupAdministrationRouteCode, groupAdministrationRouteName,
            isRouteContinuous
        );
        exeRecBuilder.setMedExeRec(exeRecPb);

        for (MedicationExecutionAction action : exeActions) {
            exeRecBuilder.addMedExeAction(toExecutionActionPB(action));
        }

        FluidIntakePB fluidIntakePb = medicationIntake
            .calcFluidIntake(isRouteContinuous, dosageGroupPb, exeActions, null);
        exeRecBuilder.setIntake(fluidIntakePb);

        // 即使预计余量已为零，仍保留补录先前遗漏的动作所需的选项。
        exeRecBuilder.addAllNextActionType(
            MedicationActionRules.getNextActionTypes(isRouteContinuous, exeActions));

        return exeRecBuilder.build();
    }

    GetDeletedExeRecordsResp.DeletedRecord toDeletedRecordPB(
        MedicationExecutionRecord record, String deletedAccountName
    ) {
        MedicationDosageGroupPB dosageGroup =
            ProtoUtils.decodeDosageGroup(record.getMedicationDosageGroup());
        return GetDeletedExeRecordsResp.DeletedRecord.newBuilder()
            .setMedExeRecId(record.getId())
            .setDosageGroupDisplayName(dosageGroup.getDisplayName())
            .setPlanTimeIso8601(TimeUtils.toIso8601String(record.getPlanTime(), zoneId))
            .setDeleteTimeIso8601(TimeUtils.toIso8601String(record.getDeleteTime(), zoneId))
            .setDeleteAccountId(deletedAccountName)
            .setDeleteReason(record.getDeleteReason())
            .build();
    }

    private MedicationOrderGroupPB toOrderGroupPB(MedicationOrderGroup orderGroup) {
        String freqCode = orderGroup.getFreqCode();
        String freqName = frequencyReader.resolveDisplayName(freqCode);

        return MedicationOrderGroupPB.newBuilder()
            .setId(orderGroup.getId())
            .setHisPatientId(orderGroup.getHisPatientId())
            .setPatientId(orderGroup.getPatientId())
            .setGroupId(orderGroup.getGroupId())
            .setMedicalOrderIds(ProtoUtils.decodeOrderIds(orderGroup.getMedicalOrderIds()))
            .setHisMrn(orderGroup.getHisMrn())
            .setOrderingDoctor(orderGroup.getOrderingDoctor())
            .setOrderingDoctorId(orderGroup.getOrderingDoctorId())
            .setDepartmentId(orderGroup.getDeptId())
            .setOrderType(orderGroup.getOrderType())
            .setStatus(orderGroup.getStatus())
            .setOrderTimeIso8601(TimeUtils.toIso8601String(orderGroup.getOrderTime(), zoneId))
            .setStopTimeIso8601(TimeUtils.toIso8601String(orderGroup.getStopTime(), zoneId))
            .setCancelTimeIso8601(TimeUtils.toIso8601String(orderGroup.getCancelTime(), zoneId))
            .setOrderValidity(
                MedicationOrderEnums.normalizeValidity(orderGroup.getOrderValidity()))
            .setIsSuperseded(orderGroup.isSuperseded())
            .setFromManual(orderGroup.isFromManual())
            .setInconsistencyExplanation(orderGroup.getInconsistencyExplanation())
            .setDosageGroup(ProtoUtils.decodeDosageGroup(orderGroup.getMedicationDosageGroup()))
            .setOrderDurationType(MedicationOrderEnums.normalizeDurationType(
                orderGroup.getOrderDurationType()))
            .setFreqCode(freqCode)
            .setFreqName(freqName)
            .setPlanTimeIso8601(TimeUtils.toIso8601String(orderGroup.getPlanTime(), zoneId))
            .setFirstDayExeCount(orderGroup.getFirstDayExeCount() == null
                ? 0 : orderGroup.getFirstDayExeCount())
            .setAdministrationRouteCode(orderGroup.getAdministrationRouteCode())
            .setAdministrationRouteName(orderGroup.getAdministrationRouteName())
            .setNote(StrUtils.isBlank(orderGroup.getNote()) ? "" : orderGroup.getNote())
            .setReviewer(orderGroup.getReviewer())
            .setReviewerId(orderGroup.getReviewerId())
            .setReviewTimeIso8601(TimeUtils.toIso8601String(orderGroup.getReviewTime(), zoneId))
            .setCreatedAtIso8601(TimeUtils.toIso8601String(orderGroup.getCreatedAt(), zoneId))
            .build();
    }

    private MedicationExecutionRecordPB toExecutionRecordPB(
        MedicationExecutionRecord exeRecord,
        String groupAdministrationRouteCode,
        String groupAdministrationRouteName,
        Boolean isRouteContinuous
    ) {
        String routeCode = !StrUtils.isBlank(exeRecord.getAdministrationRouteCode()) ?
            exeRecord.getAdministrationRouteCode() : groupAdministrationRouteCode;
        String routeName = !StrUtils.isBlank(exeRecord.getAdministrationRouteName()) ?
            exeRecord.getAdministrationRouteName() : groupAdministrationRouteName;
        Boolean isRouteContinuousForExeRec = exeRecord.getIsContinuous() != null ?
            exeRecord.getIsContinuous() : isRouteContinuous;
        MedicationDosageGroupPB exeDosageGroupPb =
            ProtoUtils.decodeDosageGroup(exeRecord.getMedicationDosageGroup());
        return MedicationExecutionRecordPB.newBuilder()
            .setId(exeRecord.getId())
            .setMedicationOrderGroupId(exeRecord.getMedicationOrderGroupId())
            .setHisOrderGroupId(exeRecord.getHisOrderGroupId())
            .setPlanTimeIso8601(TimeUtils.toIso8601String(exeRecord.getPlanTime(), zoneId))
            .setStartTimeIso8601(TimeUtils.toIso8601String(exeRecord.getStartTime(), zoneId))
            .setEndTimeIso8601(TimeUtils.toIso8601String(exeRecord.getEndTime(), zoneId))
            .setIsDeleted(exeRecord.getIsDeleted() ? 1 : 0)
            .setDeleteAccountId(exeRecord.getDeleteAccountId())
            .setDeleteTimeIso8601(TimeUtils.toIso8601String(exeRecord.getDeleteTime(), zoneId))
            .setDeleteReason(exeRecord.getDeleteReason())
            .setUserTouched(exeRecord.getUserTouched() ? 1 : 0)
            .setBarCode(exeRecord.getBarCode())
            .setHisExecuteId(exeRecord.getHisExecuteId())
            .setDosageGroup(exeDosageGroupPb)
            .setIsPersonalMedications(
                exeRecord.getIsPersonalMedications() == null ? 0 :
                (exeRecord.getIsPersonalMedications() ? 1 : 0)
            )
            .setAdministrationRouteCode(routeCode)
            .setAdministrationRouteName(routeName)
            .setIsContinuous(isRouteContinuousForExeRec)
            .setShouldCalculateRate(exeRecord.getShouldCalculateRate())
            .setMedicationChannel(exeRecord.getMedicationChannel())
            .setMedicationChannelName(exeRecord.getMedicationChannelName())
            .setComments(exeRecord.getComments())
            .setCreateAccountId(exeRecord.getCreateAccountId())
            .setCreatedAtIso8601(TimeUtils.toIso8601String(exeRecord.getCreatedAt(), zoneId))
            .build();
    }

    private MedicationExecutionActionPB toExecutionActionPB(MedicationExecutionAction exeAction) {
        MedicationExecutionActionPB.Builder builder = MedicationExecutionActionPB.newBuilder()
            .setId(exeAction.getId())
            .setMedicationExecutionRecordId(exeAction.getMedicationExecutionRecordId())
            .setCreateAccountId(exeAction.getCreateAccountId())
            .setCreateAccountName(exeAction.getCreateAccountName())
            .setCreatedAtIso8601(TimeUtils.toIso8601String(exeAction.getCreatedAt(), zoneId))
            .setActionType(exeAction.getActionType())
            .setAdministrationRate(exeAction.getAdministrationRate())
            .setIntakeVolMl(exeAction.getIntakeVolMl())
            .setIsDeleted(exeAction.getIsDeleted() ? 1 : 0)
            .setDeleteAccountId(exeAction.getDeleteAccountId())
            .setDeleteTimeIso8601(TimeUtils.toIso8601String(exeAction.getDeleteTime(), zoneId));

        MedicationRateCalculationPB storedRate = null;
        if (!StrUtils.isBlank(exeAction.getMedicationRate())) {
            storedRate = ProtoUtils.decodeMedicationRateCalculation(exeAction.getMedicationRate());
        }
        if (storedRate != null) builder.setRateCalculation(storedRate);
        return builder.build();
    }

    private final String zoneId;
    private final String notStartedText;
    private final String inProgressText;
    private final String completedText;
    private final AdministrationReader administrationReader;
    private final MedicationIntakeService medicationIntake;
    private final MedicationFrequencyReader frequencyReader;
}
