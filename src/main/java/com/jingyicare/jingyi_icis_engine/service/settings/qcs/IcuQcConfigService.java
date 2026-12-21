package com.jingyicare.jingyi_icis_engine.service.settings.qcs;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuItem;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.service.users.menu.MenuMeta;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

@Service
public class IcuQcConfigService {
    public IcuQcConfigService(
        ProtoConfig proto, IcuQcConfigReader reader, SettingsStore store, UserQuery users,
        MenuMeta menus, LockExecutor locks
    ) {
        this.messages = proto.getConfig().getText().getStatusCodeMsgList();
        this.reader = reader;
        this.store = store;
        this.users = users;
        this.menus = menus;
        this.locks = locks;
    }

    @Transactional(readOnly = true)
    public GetIqcConfigResp getIqcConfig(String json) {
        try {
            ProtoUtils.parseJsonToProto(json, GetIqcConfigReq.newBuilder());
        } catch (IOException e) {
            return failure(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return failure(StatusCode.ACCOUNT_NOT_FOUND);
        if (!canConfigure(account)) return failure(StatusCode.NO_PERMISSION_TO_OPERATE);
        IcuQcConfigPB current = reader.getReportConfig().orElse(null);
        if (current == null) {
            return GetIqcConfigResp.newBuilder().setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.INTERNAL_EXCEPTION, CORRUPT)).build();
        }
        return GetIqcConfigResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK))
            .setIqcConfig(current).setDefaultConfig(reader.defaults())
            .setVersion(version(current)).build();
    }

    private GetIqcConfigResp failure(StatusCode code) {
        return GetIqcConfigResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(messages, code)).build();
    }

    public GenericResp updateIqcConfig(String json) {
        final UpdateIqcConfigReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, UpdateIqcConfigReq.newBuilder());
        } catch (IOException e) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }
        if (!request.hasIqcConfig()) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.ACCOUNT_NOT_FOUND);
        }
        if (!canConfigure(account)) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.NO_PERMISSION_TO_OPERATE);
        }
        if (request.getExpectedVersion().isBlank()) return conflict();
        final IcuQcConfigPB next;
        try {
            next = IcuQcConfigRules.validate(request.getIqcConfig(), reader.defaults());
        } catch (IllegalArgumentException e) {
            return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.INVALID_PARAM_VALUE, e.getMessage()));
        }

        String key = LockKeys.systemSettings(SettingsStore.GET_IQC_CONFIG);
        return locks.execute(List.of(key), () -> {
            // 等待全院配置锁期间，编辑权限和当前配置都可能改变。
            CurrentAccount editor = users.getCurrentAccount();
            if (editor == null || !canConfigure(editor)) {
                return ReturnCodeUtils.genericResponse(
                    messages, StatusCode.NO_PERMISSION_TO_OPERATE);
            }
            IcuQcConfigPB current = reader.getReportConfig().orElse(null);
            if (current == null) {
                return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
                    messages, StatusCode.INTERNAL_EXCEPTION, CORRUPT));
            }
            if (!request.getExpectedVersion().equals(version(current))) return conflict();
            if (!current.equals(next)) store.saveIcuQcConfigPB(next, editor.autoAcctId());
            return ReturnCodeUtils.genericResponse(messages, StatusCode.OK);
        });
    }

    private GenericResp conflict() {
        return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
            messages, StatusCode.INVALID_PARAM_VALUE, "全院质控配置已变更，请重新加载后核对"));
    }

    // 版本绑定所见的整份有效配置，也覆盖未落库时的医院默认规则。
    private static String version(IcuQcConfigPB value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.toByteArray()));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("无法生成全院质控配置版本", error);
        }
    }

    /** 全院共用，同一有效科室必须同时具备配置权限和质控配置入口。 */
    private boolean canConfigure(CurrentAccount account) {
        String id = account.rbacAcctId();
        return UserQuery.ADMIN_ACCOUNT_ID.equals(id)
            || users.getAllDeptInfoByAccountId(id).stream().anyMatch(dept ->
                users.hasPermission(id, dept.getDeptId(), CONFIGURATION).getSecond()
                    && menuEnabled(dept.getDeptId()));
    }

    private boolean menuEnabled(String deptId) {
        MenuItem fallback = MenuMeta.findBuiltinMenuItem(menus.getConfig(), QC_SETTINGS);
        if (fallback == null) return false;
        MenuConfigPB menu;
        try {
            menu = store.getMenuConfigPB(deptId);
        } catch (SettingsStore.DecodeException e) {
            return false;
        }
        if (menu == null) menu = menus.getConfig();
        if (!menu.getDeptId().isBlank() && !deptId.equals(menu.getDeptId())) return false;
        // 不调用会加锁补写的菜单服务。旧菜单缺项使用内置值，明确未分配或停用则拒绝。
        MenuItem item = MenuMeta.findBuiltinMenuItem(menu, QC_SETTINGS);
        if (item == null) item = fallback;
        return !item.getDisabled() && item.getGroupId() == CONFIG_GROUP
            && MenuMeta.getLeafGroupIds(menu).contains(CONFIG_GROUP);
    }

    private static final int CONFIGURATION = 6;
    private static final int CONFIG_GROUP = 16;
    private static final int QC_SETTINGS = 55;
    private static final String CORRUPT = "全院质控配置异常，请联系管理员核对原配置";
    private final List<String> messages;
    private final IcuQcConfigReader reader;
    private final SettingsStore store;
    private final UserQuery users;
    private final MenuMeta menus;
    private final LockExecutor locks;
}
