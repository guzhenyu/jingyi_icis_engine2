package com.jingyicare.jingyi_icis_engine.service.lis;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientLisRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientLisResultsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientLisResultsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.OverviewLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

@Service
public class PatientLisService {
    public PatientLisService(
        ProtoConfig config, PatientReader patients, PatientLisReader reader,
        LisMetaReader meta, PatientLisDeletion deletion
    ) {
        this.messages = config.getConfig().getText().getStatusCodeMsgList();
        this.zoneId = config.getConfig().getZoneId();
        this.patients = patients;
        this.reader = reader;
        this.meta = meta;
        this.deletion = deletion;
    }

    public GetPatientLisResultsResp getPatientLisResults(String json) {
        GetPatientLisResultsResp.Builder response = GetPatientLisResultsResp.newBuilder();
        GetPatientLisResultsReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, GetPatientLisResultsReq.newBuilder());
        } catch (Exception e) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.PARSE_JSON_FAILED)).build();
        }
        LocalDateTime start = LisMapper.time(request.getQueryStartIso8601());
        LocalDateTime end = LisMapper.time(request.getQueryEndIso8601());
        if (start == null || end == null || end.isBefore(start)) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.INVALID_TIME_RANGE)).build();
        }
        PatientRecord patient = patients.findById(request.getPid()).orElse(null);
        if (patient == null) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.PATIENT_NOT_FOUND)).build();
        }
        List<PatientLisItemPB> reports = displayReports(patient, start, end);
        return response.setRt(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK))
            .addAllItem(LisOverviewAssembler.forDoctor(reports, formatter(reports))).build();
    }

    public List<OverviewLisItemPB> nursingReports(
        PatientRecord patient, LocalDateTime start, LocalDateTime end
    ) {
        List<PatientLisItemPB> reports = displayReports(patient, start, end);
        return LisOverviewAssembler.forNursing(reports, formatter(reports));
    }

    public GenericResp deletePatientLisRecord(String json) {
        DeletePatientLisRecordReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, DeletePatientLisRecordReq.newBuilder());
        } catch (Exception e) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }
        return deletion.delete(request.getReportId());
    }

    private List<PatientLisItemPB> displayReports(
        PatientRecord patient, LocalDateTime start, LocalDateTime end
    ) {
        // 沿用页面对历史残缺报告的过滤，原始查询和日快照不依赖名称。
        return reader.readReports(patient.getHisPatientId(), start, end).stream()
            .filter(item -> !item.getReportId().isBlank() && !item.getLisItemName().isBlank())
            .toList();
    }

    private LisResultFormatter formatter(List<PatientLisItemPB> reports) {
        Set<String> codes = reports.stream().flatMap(item -> item.getResultsList().stream())
            .map(PatientLisResultPB::getExternalParamCode).collect(Collectors.toSet());
        return new LisResultFormatter(meta.externalParams(codes), zoneId);
    }

    private final List<String> messages;
    private final String zoneId;
    private final PatientReader patients;
    private final PatientLisReader reader;
    private final LisMetaReader meta;
    private final PatientLisDeletion deletion;
}
