package com.jingyicare.jingyi_icis_engine.service.doctors;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.PatientDiagnosis;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisRules;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisRules.Period;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.PatientDiagnosisReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.PatientDiagnosisWriter;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

/** 诊断接口。计算时一次读取所有阶段的证据，确诊和排除由患者诊断写服务处理。 */
@Service
@RequiredArgsConstructor
public class PatientDiagnoseService {
    public GetDiseaseMetaResp getDiseaseMeta(String json) {
        GetDiseaseMetaReq request = parse(json, GetDiseaseMetaReq.newBuilder());
        GetDiseaseMetaResp.Builder result = GetDiseaseMetaResp.newBuilder();
        if (request == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        return result.setRt(code(StatusCode.OK))
            .addAllDiseaseMeta(config.getConfig().getDiagnosis().getDiseaseMetaList()).build();
    }

    public CalcDiseaseMetricResp calcDiseaseMetric(String json) {
        CalcDiseaseMetricReq request = parse(json, CalcDiseaseMetricReq.newBuilder());
        CalcDiseaseMetricResp.Builder result = CalcDiseaseMetricResp.newBuilder();
        if (request == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        Period period = Period.parse(request.getStartTimeIso8601(), request.getEndTimeIso8601(),
            null, null);
        if (period.status() != StatusCode.OK) return result.setRt(code(period.status())).build();
        StatusCode owner = reader.checkDepartment(request.getPid(), request.getDeptId());
        if (owner != StatusCode.OK) return result.setRt(code(owner)).build();

        DiseaseMetaPB meta = rules.disease(request.getDiseaseCode());
        // 未配置疾病沿用原有的空计算结果。
        if (meta == null) return result.setRt(code(StatusCode.OK)).build();
        List<String> codes = meta.getPhaseList().stream()
            .flatMap(phase -> phase.getItemList().stream())
            .filter(DiseaseItemMetaPB::getAutoCalculated)
            .map(DiseaseItemMetaPB::getCode).distinct().toList();
        Map<String, DiseaseItemPB> items = fetcher.fetchItems(
            request.getPid(), request.getDeptId(), codes, period.start(), period.end());
        for (DiseasePhaseMetaPB phase : meta.getPhaseList()) {
            DiseasePhasePB.Builder output = DiseasePhasePB.newBuilder().setCode(phase.getCode());
            for (DiseaseItemMetaPB item : phase.getItemList()) {
                DiseaseItemPB value = items.get(item.getCode());
                if (item.getAutoCalculated() && value != null) output.addItem(value);
            }
            if (output.getItemCount() > 0) result.addDiseasePhase(output);
        }
        return result.setRt(code(StatusCode.OK)).build();
    }

    public GetDiseaseItemDetailsResp getDiseaseItemDetails(String json) {
        GetDiseaseItemDetailsReq request = parse(json, GetDiseaseItemDetailsReq.newBuilder());
        GetDiseaseItemDetailsResp.Builder result = GetDiseaseItemDetailsResp.newBuilder();
        if (request == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        Period period = Period.parse(request.getQueryStartIso8601(), request.getQueryEndIso8601(),
            null, null);
        if (period.status() != StatusCode.OK) return result.setRt(code(period.status())).build();
        StatusCode owner = reader.checkDepartment(request.getPid(), request.getDeptId());
        if (owner != StatusCode.OK) return result.setRt(code(owner)).build();
        DiseaseItemDetailsPB details = fetcher.fetchDiseaseItemDetails(
            request.getPid(), request.getDeptId(), request.getDiseaseItemCode(),
            period.start(), period.end());
        if (details == null) return result.setRt(code(StatusCode.DISEASE_ITEM_NOT_FOUND)).build();
        return result.setRt(code(StatusCode.OK)).setDiseaseItemDetails(details).build();
    }

    public ConfirmDiseaseResp confirmDisease(String json) {
        ConfirmDiseaseReq request = parse(json, ConfirmDiseaseReq.newBuilder());
        ConfirmDiseaseResp.Builder result = ConfirmDiseaseResp.newBuilder();
        if (request == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        PatientDiagnosisWriter.Confirmation confirmation = writer.confirm(request);
        return result.setRt(confirmation.status()).setId(confirmation.id()).build();
    }

    public GenericResp excludeDisease(String json) {
        ExcludeDiseaseReq request = parse(json, ExcludeDiseaseReq.newBuilder());
        return ReturnCodeUtils.genericResponse(request == null
            ? code(StatusCode.PARSE_JSON_FAILED) : writer.exclude(request));
    }

    public GetConfirmedDiseasesResp getConfirmedDiseases(String json) {
        GetConfirmedDiseasesReq request = parse(json, GetConfirmedDiseasesReq.newBuilder());
        GetConfirmedDiseasesResp.Builder result = GetConfirmedDiseasesResp.newBuilder();
        if (request == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        Period period = history(request.getQueryStartIso8601(), request.getQueryEndIso8601());
        if (period.status() != StatusCode.OK) return result.setRt(code(period.status())).build();
        return result.setRt(code(StatusCode.OK)).addAllConfirmedDisease(
            reader.confirmed(request.getDeptId(), request.getMrnOrName(), period)).build();
    }

    public GetExcludedDiseasesResp getExcludedDiseases(String json) {
        GetExcludedDiseasesReq request = parse(json, GetExcludedDiseasesReq.newBuilder());
        GetExcludedDiseasesResp.Builder result = GetExcludedDiseasesResp.newBuilder();
        if (request == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        Period period = history(request.getQueryStartIso8601(), request.getQueryEndIso8601());
        if (period.status() != StatusCode.OK) return result.setRt(code(period.status())).build();
        return result.setRt(code(StatusCode.OK)).addAllExcludedDisease(
            reader.excluded(request.getDeptId(), request.getMrnOrName(), period)).build();
    }

    public GetDiagnosisDetailsResp getDiagnosisDetails(String json) {
        GetDiagnosisDetailsReq request = parse(json, GetDiagnosisDetailsReq.newBuilder());
        GetDiagnosisDetailsResp.Builder result = GetDiagnosisDetailsResp.newBuilder();
        if (request == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        PatientDiagnosis diagnosis = reader.find(request.getId());
        if (diagnosis == null) {
            return result.setRt(code(StatusCode.PATIENT_DISEASE_NOT_CONFIRMED)).build();
        }
        DiseasePB disease = ProtoUtils.decodeDisease(diagnosis.getDiseasePbtxt());
        if (disease == null) return result.setRt(code(StatusCode.DISEASE_DECODE_FAILED)).build();
        return result.setRt(code(StatusCode.OK)).setDiseaseDetails(disease).build();
    }

    private Period history(String from, String to) {
        return Period.parse(from, to, LocalDateTime.of(1900, 1, 1, 0, 0),
            LocalDateTime.of(9900, 1, 1, 0, 0));
    }

    private <T extends Message> T parse(String json, Message.Builder builder) {
        if (json == null) return null;
        try {
            return ProtoUtils.parseJsonToProto(json, builder);
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private ReturnCode code(StatusCode status) {
        return config.getReturnCode(status);
    }

    private final ConfigProtoService config;
    private final DiagnosisRules rules;
    private final PatientDiagnosisReader reader;
    private final PatientDiagnosisWriter writer;
    private final DoctorDataFetcher fetcher;
}
