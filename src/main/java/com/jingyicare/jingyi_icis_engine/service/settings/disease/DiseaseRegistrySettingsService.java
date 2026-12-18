package com.jingyicare.jingyi_icis_engine.service.settings.disease;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.DeptDiseaseRegistrySettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.DiseaseRegistrySettingsPB;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryEnums;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryEnums.Disease;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryResponse.Status;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;

/** 读操作加入专病库的只读事务。写操作按科室锁住整行，按病种检查所见版本。 */
@Service
@RequiredArgsConstructor
public class DiseaseRegistrySettingsService {
    public record Item(
        String id, String label, List<String> keywords, List<String> suspectKeywords,
        DiseaseRegistrySettings settings, DiseaseRegistrySettings defaults,
        String version, boolean configured
    ) {}

    public record SaveRequest(
        String deptId, String disease, DiseaseRegistrySettings settings, String expectedVersion
    ) {}

    public record SaveResult(Status rt, Item disease, boolean changed) {
        static SaveResult failure(StatusCode code, String message) {
            return new SaveResult(new Status(code.getNumber(), message), null, false);
        }
    }

    /** 已有设置损坏时阻止回退和覆盖，以免擅自改变筛选和导出范围。 */
    public static final class Corrupt extends RuntimeException {
        Corrupt() {
            super("科室专病库配置异常，请联系管理员核对原配置");
        }
    }

    /** 调用方已核验科室访问权限。缺少配置只组装默认值，不补建数据库记录。 */
    public List<Item> list(String deptId) {
        Department current = read(deptId);
        return RegistryEnums.DISEASES.stream().map(current::item).toList();
    }

    public SaveResult save(SaveRequest request) {
        String deptId = request.deptId();
        if (deptId == null || deptId.isBlank() || deptId.length() > 128
            || !deptId.equals(deptId.strip()) || "0".equals(deptId)) {
            return SaveResult.failure(StatusCode.INVALID_DEPARTMENT_ID, "请选择有效科室");
        }
        if (editor(deptId) == null) return denied();
        Disease disease = RegistryEnums.DISEASES.stream()
            .filter(d -> d.id().equals(request.disease())).findFirst().orElse(null);
        if (disease == null || request.settings() == null) {
            return SaveResult.failure(StatusCode.INVALID_PARAM_VALUE, "请指定病种和完整配置");
        }
        DiseaseRegistrySettings next;
        try {
            next = request.settings().validated();
        } catch (IllegalArgumentException invalid) {
            return SaveResult.failure(StatusCode.INVALID_PARAM_VALUE, invalid.getMessage());
        }

        String key = LockKeys.deptSystemSettings(
            deptId, SettingsStore.GET_DEPT_DISEASE_REGISTRY_SETTINGS);
        return locks.execute(List.of(key), () -> {
            CurrentAccount account = editor(deptId);
            if (account == null) return denied();
            try {
                Department current = read(deptId);
                Item before = current.item(disease);
                if (!before.version().equals(request.expectedVersion())) {
                    return new SaveResult(new Status(StatusCode.INVALID_PARAM_VALUE_VALUE,
                        "该病种的科室配置已变化，请重新加载后核对"), before, true);
                }
                if (before.settings().equals(next)) return new SaveResult(OK, before, false);
                DeptDiseaseRegistrySettingsPB merged = current.replace(disease.id(), next);
                store.saveDiseaseRegistrySettingsPB(deptId, merged, account.autoAcctId());
                return new SaveResult(OK, view(deptId, disease, next), false);
            } catch (Corrupt error) {
                return SaveResult.failure(StatusCode.INTERNAL_EXCEPTION, error.getMessage());
            }
        });
    }

    private CurrentAccount editor(String deptId) {
        CurrentAccount account = users.getCurrentAccount();
        if (account == null || !users.departmentExists(deptId)) return null;
        if (UserQuery.ADMIN_ACCOUNT_ID.equals(account.rbacAcctId())) return account;
        return users.canAccessDept(account, deptId)
            && users.hasPermission(account.rbacAcctId(), deptId, CONFIGURATION).getSecond()
            ? account : null;
    }

    private static SaveResult denied() {
        return SaveResult.failure(StatusCode.NO_PERMISSION_TO_OPERATE, "无权修改该科室专病库配置");
    }

    private Department read(String deptId) {
        try {
            DeptDiseaseRegistrySettingsPB saved = store.getDiseaseRegistrySettingsPB(deptId);
            if (saved == null) {
                return new Department(deptId, DeptDiseaseRegistrySettingsPB.getDefaultInstance(),
                    Map.of());
            }
            if (saved.getDiseasesCount() == 0) throw new Corrupt();
            Map<String, Integer> indexes = new HashMap<>();
            for (int i = 0; i < saved.getDiseasesCount(); i++) {
                String id = saved.getDiseases(i).getDisease();
                if (id.isBlank() || indexes.put(id, i) != null) throw new Corrupt();
            }
            return new Department(deptId, saved, indexes);
        } catch (SettingsStore.DecodeException error) {
            throw new Corrupt();
        }
    }

    private record Department(
        String deptId, DeptDiseaseRegistrySettingsPB saved, Map<String, Integer> indexes
    ) {
        Item item(Disease disease) {
            Integer index = indexes.get(disease.id());
            try {
                return view(deptId, disease, index == null ? null
                    : DiseaseRegistrySettings.from(saved.getDiseases(index)));
            } catch (IllegalArgumentException error) {
                throw new Corrupt();
            }
        }

        DeptDiseaseRegistrySettingsPB replace(String id, DiseaseRegistrySettings next) {
            DeptDiseaseRegistrySettingsPB.Builder merged = saved.toBuilder();
            Integer index = indexes.get(id);
            DiseaseRegistrySettingsPB value = next.toSettingsPB(id);
            if (index == null) return merged.addDiseases(value).build();
            // 保留其他病种和新版本可能添加的字段。
            return merged.setDiseases(index, value.toBuilder()
                .setUnknownFields(saved.getDiseases(index).getUnknownFields())).build();
        }
    }

    private static Item view(String deptId, Disease disease, DiseaseRegistrySettings saved) {
        DiseaseRegistrySettings defaults = DiseaseRegistrySettings.defaults(disease);
        DiseaseRegistrySettings value = saved == null ? defaults : saved;
        String version = version(deptId, value.toSettingsPB(disease.id()));
        return new Item(disease.id(), disease.label(), value.keywords(), value.suspectKeywords(),
            value, defaults, version, saved != null);
    }

    // 版本只绑定当前科室和病种的实际配置，其他病种保存不影响本次编辑。
    private static String version(String deptId, DiseaseRegistrySettingsPB settings) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(deptId.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return HexFormat.of().formatHex(digest.digest(settings.toByteArray()));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("无法生成科室专病库配置版本", error);
        }
    }

    private static final int CONFIGURATION = 6;
    private static final Status OK = new Status(StatusCode.OK_VALUE, "");
    private final SettingsStore store;
    private final UserQuery users;
    private final LockExecutor locks;
}
