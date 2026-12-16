package com.jingyicare.jingyi_icis_engine.service.tubes;

import java.util.function.BiFunction;

import org.springframework.stereotype.Service;

import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.PatientTubeReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.PatientTubeStatusWriter;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.PatientTubeWriter;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.PatientTubeWriter.Added;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

/** 患者管路接口。解析、登录校验在事务外，锁内业务由管段和维护记录分别处理。 */
@Service
@RequiredArgsConstructor
public class PatientTubeService {
    public GetPatientTubeRecordsResp getPatientTubeRecords(String json) {
        GetPatientTubeRecordsReq req = parse(json, GetPatientTubeRecordsReq.newBuilder());
        if (req == null) {
            return GetPatientTubeRecordsResp.newBuilder().setRt(
                config.getReturnCode(StatusCode.PARSE_JSON_FAILED)).build();
        }
        return reader.records(req);
    }

    public GetPatientTubeStatusResp getPatientTubeStatus(String json) {
        GetPatientTubeStatusReq req = parse(json, GetPatientTubeStatusReq.newBuilder());
        if (req == null || users.getCurrentAccount() == null) {
            return GetPatientTubeStatusResp.newBuilder().setRt(config.getReturnCode(
                req == null ? StatusCode.PARSE_JSON_FAILED : StatusCode.ACCOUNT_NOT_FOUND)).build();
        }
        return reader.status(req);
    }

    public NewPatientTubeResp newPatientTube(String json) {
        return insert(json, NewPatientTubeReq.newBuilder(), writer::insert);
    }

    public NewPatientTubeResp replacePatientTube(String json) {
        return insert(json, ReplacePatientTubeReq.newBuilder(), writer::replace);
    }

    public GenericResp removePatientTube(String json) {
        return write(json, RemovePatientTubeReq.newBuilder(), writer::remove);
    }

    public GenericResp deletePatientTube(String json) {
        return write(json, DeletePatientTubeReq.newBuilder(), writer::delete);
    }

    public GenericResp retainTubeOnDischarge(String json) {
        return write(json, RetainTubeOnDischargeReq.newBuilder(), writer::retain);
    }

    public GenericResp updatePatientTubeAttr(String json) {
        try {
            return write(json, UpdatePatientTubeAttrReq.newBuilder(), writer::update);
        } catch (PatientTubeWriter.FixedHandover e) {
            ReturnCode result = config.getReturnCode(StatusCode.INVALID_TIME_RANGE).toBuilder()
                .setMsg("不能单独修改换管交接时间，请保留前段拔管和后段插管的原时间。").build();
            return ReturnCodeUtils.genericResponse(result);
        }
    }

    public GenericResp newPatientTubeStatus(String json) {
        return write(json, NewPatientTubeStatusReq.newBuilder(), statuses::add);
    }

    public GenericResp deletePatientTubeStatus(String json) {
        return write(json, DeletePatientTubeStatusReq.newBuilder(), statuses::delete);
    }

    private <R extends Message> NewPatientTubeResp insert(
        String json, Message.Builder builder, BiFunction<R, CurrentAccount, Added> action
    ) {
        R request = parse(json, builder);
        CurrentAccount account = request == null ? null : users.getCurrentAccount();
        Added result = request == null ? new Added(StatusCode.PARSE_JSON_FAILED, 0)
            : account == null ? new Added(StatusCode.ACCOUNT_NOT_FOUND, 0)
            : action.apply(request, account);
        return NewPatientTubeResp.newBuilder().setRt(writeResult(result.status()))
            .setId(result.id()).build();
    }

    private <R extends Message> GenericResp write(
        String json, Message.Builder builder, BiFunction<R, CurrentAccount, StatusCode> action
    ) {
        R request = parse(json, builder);
        CurrentAccount account = request == null ? null : users.getCurrentAccount();
        StatusCode status = request == null ? StatusCode.PARSE_JSON_FAILED
            : account == null ? StatusCode.ACCOUNT_NOT_FOUND : action.apply(request, account);
        return ReturnCodeUtils.genericResponse(writeResult(status));
    }

    private ReturnCode writeResult(StatusCode code) {
        ReturnCode result = config.getReturnCode(code);
        if (code != StatusCode.INVALID_TIME_RANGE) return result;
        return result.toBuilder().setMsg("请先核对维护记录和管段时间。"
            + "维护时间须在插管时间或之后，且早于拔管时间。").build();
    }

    private static <R extends Message> R parse(String json, Message.Builder builder) {
        try {
            return ProtoUtils.parseJsonToProto(json, builder);
        } catch (Exception e) {
            return null;
        }
    }

    private final ConfigProtoService config;
    private final UserQuery users;
    private final PatientTubeReader reader;
    private final PatientTubeWriter writer;
    private final PatientTubeStatusWriter statuses;
}
