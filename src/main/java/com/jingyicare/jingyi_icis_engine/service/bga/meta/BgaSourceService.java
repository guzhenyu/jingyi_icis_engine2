package com.jingyicare.jingyi_icis_engine.service.bga.meta;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaSyncSourceReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaSyncSourceResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveBgaSyncSourceReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaSyncSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
public class BgaSourceService {
    public BgaSourceService(
        ProtoConfig config, BgaMetaReader reader, SettingsStore settings,
        UserQuery users, LockExecutor lockExecutor
    ) {
        this.messages = config.getConfig().getText().getStatusCodeMsgList();
        this.reader = reader;
        this.settings = settings;
        this.users = users;
        this.lockExecutor = lockExecutor;
    }

    // 来源、项目映射与参数映射取自同一个数据库快照，读取时不补建配置。
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public GetBgaSyncSourceResp getBgaSyncSource(String json) {
        final GetBgaSyncSourceReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, GetBgaSyncSourceReq.newBuilder());
        } catch (Exception e) {
            return error(StatusCode.PARSE_JSON_FAILED);
        }
        String deptId = request.getDeptId();
        StatusCode status = reader.validateConfigAccess(deptId, users.getCurrentAccount());
        if (status != StatusCode.OK) return error(status);
        return readSource(deptId);
    }

    public GenericResp saveBgaSyncSource(String json) {
        final SaveBgaSyncSourceReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, SaveBgaSyncSourceReq.newBuilder());
        } catch (Exception e) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.ACCOUNT_NOT_FOUND);
        }
        String deptId = request.getDeptId();
        if (StrUtils.isBlank(deptId)) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.DEPT_IS_EMPTY);
        }
        BgaSyncSourcePB source = request.getSource();
        if (!source.hasFromLis()) {
            return ReturnCodeUtils.genericResponse(invalid("请选择血气同步来源"));
        }
        if (!validCategory(source)) {
            return ReturnCodeUtils.genericResponse(invalid("请选择有效的观察记录血气类别"));
        }

        // 允许先选 LIS 再补齐映射。这里仅写本科室的来源设置。
        return lockExecutor.execute(List.of(LockKeys.bgaSyncSource(deptId)), () -> {
            StatusCode status = reader.validateConfigAccess(deptId, account);
            if (status != StatusCode.OK) return ReturnCodeUtils.genericResponse(messages, status);
            settings.saveBgaSyncSourcePB(deptId, source, account.autoAcctId());
            return ReturnCodeUtils.genericResponse(messages, StatusCode.OK);
        });
    }

    /** 同步入口持有科室参数锁和来源锁后调用。校验不通过时不得进入患者写入流程。 */
    @Transactional(readOnly = true)
    public GetBgaSyncSourceResp resolveForSync(String deptId) {
        StatusCode status = reader.validateDept(deptId);
        if (status != StatusCode.OK) return error(status);
        GetBgaSyncSourceResp result = readSource(deptId);
        if (result.getRt().getCode() != StatusCode.OK_VALUE) return result;
        if (!result.hasSource()) {
            return result.toBuilder().setRt(invalid("请先配置本科室的血气同步来源")).build();
        }
        if (result.getSource().getFromLis() && !result.getLisMappingReady()) {
            return result.toBuilder().clearSource()
                .setRt(invalid("请先补齐本科室的 LIS 血气项目和参数结果映射")).build();
        }
        return result;
    }

    private GetBgaSyncSourceResp readSource(String deptId) {
        GetBgaSyncSourceResp.Builder result = GetBgaSyncSourceResp.newBuilder();
        boolean ready = reader.hasLisMapping(deptId);
        result.setLisMappingReady(ready);
        final BgaSyncSourcePB stored;
        try {
            stored = settings.getBgaSyncSourcePB(deptId);
        } catch (SettingsStore.DecodeException e) {
            return result.setRt(invalid("血气同步来源配置损坏，请重新保存")).build();
        }
        if (stored != null) {
            if (!validCategory(stored)) {
                return result.setRt(invalid("观察记录的血气类别已失效，请重新选择并保存")).build();
            }
            result.setConfigured(true).setSource(stored);
        } else if (ready) {
            result.setSource(BgaSyncSourcePB.newBuilder().setFromLis(true));
        }
        return result.setRt(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK)).build();
    }

    private boolean validCategory(BgaSyncSourcePB source) {
        return source.getFromLis() || reader.isValidCategory(source.getCategoryId());
    }

    private GetBgaSyncSourceResp error(StatusCode status) {
        return GetBgaSyncSourceResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(messages, status)).build();
    }

    private ReturnCode invalid(String detail) {
        return ReturnCodeUtils.getReturnCode(messages, StatusCode.INVALID_PARAM_VALUE, detail);
    }

    private final List<String> messages;
    private final BgaMetaReader reader;
    private final SettingsStore settings;
    private final UserQuery users;
    private final LockExecutor lockExecutor;
}
