package com.jingyicare.jingyi_icis_engine.service.orders.medication;

import org.springframework.stereotype.Service;

import com.google.protobuf.util.JsonFormat;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.CalcMedRateReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.CalcMedRateResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetMedicationRateInputsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetMedicationRateInputsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.DosageFormTypeEnum;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationRateCalculationPB;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationDoseCalculator;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.Consts;

@Service
@Slf4j
public class MedicationRateService {
    public MedicationRateService(
        ConfigProtoService protoService,
        PatientReader patientReader
    ) {
        this.protoService = protoService;
        this.patientReader = patientReader;
    }

    public GetMedicationRateInputsResp getMedicationRateInputs(String requestJson) {
        final GetMedicationRateInputsReq req;
        try {
            GetMedicationRateInputsReq.Builder builder = GetMedicationRateInputsReq.newBuilder();
            JsonFormat.parser().merge(requestJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GetMedicationRateInputsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 提取参数
        MedicationDosageGroupPB dosageGroup = req.getDosageGroup();
        Long pid = req.getPid();

        // 查找患者
        final PatientRecord patientRecord = patientReader.findById(pid).orElse(null);
        if (patientRecord == null) {
            log.error("PatientRecord not found: ", pid);
            return GetMedicationRateInputsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }

        // 评估药物类型：固体/液体/不确定；固体重量；液体容量等)
        MedicationDosageGroupPB.Builder targetDGBuilder = MedicationDosageGroupPB.newBuilder();
        for (MedicationDosagePB md : dosageGroup.getMdList()) {
            MedicationDosagePB.Builder mdBuilder = md.toBuilder();
            DosageFormTypeEnum dosageFormType = DosageFormTypeEnum.DFT_UNKNOWN;

            // todo(guzhenyu): 同时有液体量&规格时，不算固体量
            double solidMg = MedicationDoseCalculator.calculateSolidMg(
                md.getSpec(), md.getDose(), md.getDoseUnit());
            if (solidMg > 0) {
                mdBuilder.setSolidMg(solidMg);
                dosageFormType = DosageFormTypeEnum.DFT_SOLID;
            }

            double liquidMl = MedicationDoseCalculator.calculateLiquidVolume(
                md.getSpec(), md.getDose(), md.getDoseUnit());
            if (md.getIntakeVolMl() > 0 || liquidMl > 0) {
                if (md.getIntakeVolMl() <= 0) mdBuilder.setIntakeVolMl(liquidMl);
                if (dosageFormType == DosageFormTypeEnum.DFT_UNKNOWN) {
                    dosageFormType = DosageFormTypeEnum.DFT_LIQUID;
                }
            }
            targetDGBuilder.addMd(mdBuilder.setFormType(dosageFormType).build());
        }
        targetDGBuilder.setDisplayName(dosageGroup.getDisplayName());
        MedicationDosageGroupPB targetDosageGroup = targetDGBuilder.build();

        // 计算相关总量
        double totalMl = 0;
        double totalMg = 0;
        int solidMedCount = 0;
        for (MedicationDosagePB md : targetDosageGroup.getMdList()) {
            totalMl += md.getIntakeVolMl();
            totalMg += md.getSolidMg();
            if (md.getFormType() == DosageFormTypeEnum.DFT_SOLID) {
                solidMedCount += 1;
            }
        }
        MedicationRateCalculationPB rateCalculation = MedicationRateCalculationPB.newBuilder()
            .setTotalMl(totalMl)
            .setSolidAmount(totalMg)
            .setSolidUnit(Consts.UNIT_MG)
            .setSolidChangable(solidMedCount > 1)  // 多种固体药物，可调整
            .setWeightKg(patientRecord.getWeight())
            .build();

        return GetMedicationRateInputsResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .setDosageGroup(targetDosageGroup)
            .setRateCalculation(rateCalculation)
            .build();
    }

    public CalcMedRateResp calcMedRate(String calcMedRateReqJson) {
        final CalcMedRateReq req;
        try {
            CalcMedRateReq.Builder builder = CalcMedRateReq.newBuilder();
            JsonFormat.parser().merge(calcMedRateReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return CalcMedRateResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 提取参数
        boolean useAdminRateAsInput = req.getUseInfusionRateAsInput();
        MedicationRateCalculationPB rateCalculation = req.getRateCalculation();

        // 计算结果
        MedicationRateCalculationPB calculatedRate =
            MedicationDoseCalculator.calcMedRate(rateCalculation, useAdminRateAsInput);
        if (calculatedRate == null) {
            return CalcMedRateResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.CALC_MED_RATE_FAILED))
                .build();
        }

        return CalcMedRateResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .setRateCalculation(calculatedRate)
            .build();
    }

    private final ConfigProtoService protoService;
    private final PatientReader patientReader;
}
