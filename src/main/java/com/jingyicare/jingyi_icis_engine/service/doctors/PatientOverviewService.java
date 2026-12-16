package com.jingyicare.jingyi_icis_engine.service.doctors;

import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.overview.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

/** 医生概览的协议、账号检查与错误响应。快照和目标写入均自行开启事务。 */
@Service
@RequiredArgsConstructor
public class PatientOverviewService {
    public GetVitalDetailsResp getVitalDetails(String json) {
        GetVitalDetailsReq.Builder req = GetVitalDetailsReq.newBuilder();
        return request(json, req, () -> {
            OverviewWindow window = window(req.getPid(),
                req.getQueryStartIso8601(), req.getQueryEndIso8601());
            return GetVitalDetailsResp.newBuilder().setRt(ok())
                .addAllVitalSignDetails(vitals.details(window, req.getVitalSignTypeIdList()))
                .build();
        }, error -> GetVitalDetailsResp.newBuilder().setRt(error).build());
    }

    public GetDailyBalanceResp getDailyBalance(String json) {
        GetDailyBalanceReq.Builder req = GetDailyBalanceReq.newBuilder();
        return request(json, req, () -> {
            requireAccount();
            OverviewWindow window = window(req.getPid(),
                req.getQueryStartIso8601(), req.getQueryEndIso8601());
            return GetDailyBalanceResp.newBuilder().setRt(ok())
                .addAllDailyBalance(balances.daily(window)).build();
        }, error -> GetDailyBalanceResp.newBuilder().setRt(error).build());
    }

    public GenericResp setTargetBalance(String json) {
        SetTargetBalanceReq.Builder req = SetTargetBalanceReq.newBuilder();
        return request(json, req, () -> {
            writer.replace(req.build(), requireAccount());
            return ReturnCodeUtils.genericResponse(ok());
        }, ReturnCodeUtils::genericResponse);
    }

    @Transactional(readOnly = true)
    public GetTargetBalancesResp getTargetBalances(String json) {
        GetTargetBalancesReq.Builder req = GetTargetBalancesReq.newBuilder();
        return request(json, req, () -> {
            OverviewWindow window = window(req.getPid(),
                req.getQueryStartIso8601(), req.getQueryEndIso8601());
            return GetTargetBalancesResp.newBuilder().setRt(ok())
                .addAllBalance(balances.targets(window)).build();
        }, error -> GetTargetBalancesResp.newBuilder().setRt(error).build());
    }

    public GetMedicationOrderViewsResp getMedicationOrderViews(String json) {
        GetMedicationOrderViewsReq.Builder req = GetMedicationOrderViewsReq.newBuilder();
        return request(json, req, () -> {
            OverviewWindow window = window(req.getPid(),
                req.getQueryStartIso8601(), req.getQueryEndIso8601());
            return GetMedicationOrderViewsResp.newBuilder().setRt(ok())
                .addAllOrder(medications.orders(window)).build();
        }, error -> GetMedicationOrderViewsResp.newBuilder().setRt(error).build());
    }

    public GetTubeViewsResp getTubeViews(String json) {
        GetTubeViewsReq.Builder req = GetTubeViewsReq.newBuilder();
        return request(json, req, () -> {
            OverviewWindow window = OverviewWindow.removals(patient(req.getPid()), req.build());
            return GetTubeViewsResp.newBuilder().setRt(ok())
                .addAllTube(tubes.tubes(window, req.getContainsActiveTube(),
                    req.getContainsRemovedTube())).build();
        }, error -> GetTubeViewsResp.newBuilder().setRt(error).build());
    }

    private <T> T request(String json, Message.Builder req, Supplier<T> action,
        Function<ReturnCode, T> failure) {
        try {
            if (json == null || json.isBlank())
                throw new OverviewRequestException(StatusCode.PARSE_JSON_FAILED);
            JsonFormat.parser().merge(json, req);
            return action.get();
        } catch (InvalidProtocolBufferException e) {
            return failure.apply(config.getReturnCode(StatusCode.PARSE_JSON_FAILED));
        } catch (OverviewRequestException e) {
            ReturnCode error = config.getReturnCode(e.code());
            if (e.getMessage() != null) error = error.toBuilder().setMsg(e.getMessage()).build();
            return failure.apply(error);
        }
    }

    private ReturnCode ok() {
        return config.getReturnCode(StatusCode.OK);
    }

    private CurrentAccount requireAccount() {
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) throw new OverviewRequestException(StatusCode.ACCOUNT_NOT_FOUND);
        return account;
    }

    private PatientRecord patient(long pid) {
        if (pid <= 0) throw new OverviewRequestException(StatusCode.PATIENT_NOT_FOUND);
        return patients.findById(pid).orElseThrow(
            () -> new OverviewRequestException(StatusCode.PATIENT_NOT_FOUND));
    }

    private OverviewWindow window(long pid, String start, String end) {
        return OverviewWindow.required(patient(pid), start, end);
    }

    private final ConfigProtoService config;
    private final UserQuery users;
    private final PatientReader patients;
    private final OverviewVitalReader vitals;
    private final OverviewBalanceReader balances;
    private final TargetBalanceWriter writer;
    private final OverviewMedicationReader medications;
    private final OverviewTubeReader tubes;
}
