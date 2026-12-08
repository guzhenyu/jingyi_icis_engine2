package com.jingyicare.jingyi_icis_engine.service.orders.meta.settings;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.MedicalOrderTypeNamePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderConfigPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
public class NursingOrderSettingsService {
    public NursingOrderSettingsService(SettingsStore settingsStore, LockExecutor lockExecutor) {
        this.settingsStore = settingsStore;
        this.lockExecutor = lockExecutor;
    }

    public NursingOrderConfigPB get(String deptId) {
        return settingsStore.getNursingOrderSettingsPB(deptId);
    }

    public StatusCode update(String deptId, NursingOrderConfigPB settings, String actor) {
        if (!validRules(settings.getAllowedOrderTypeList())) return StatusCode.INVALID_PARAM_VALUE;

        String lockKey = LockKeys.deptSystemSettings(
            deptId, SettingsStore.GET_NURSING_ORDER_SETTINGS);
        return lockExecutor.execute(List.of(lockKey), () -> {
            settingsStore.saveNursingOrderSettingsPB(deptId, settings, actor);
            return StatusCode.OK;
        });
    }

    private static boolean validRules(List<MedicalOrderTypeNamePB> rules) {
        Set<String> types = new HashSet<>();
        for (MedicalOrderTypeNamePB rule : rules) {
            if (!validTerm(rule.getType()) || !types.add(rule.getType())) return false;
            Set<String> names = new HashSet<>(rule.getNameList());
            if (names.isEmpty() || names.size() != rule.getNameCount()
                || !names.stream().allMatch(NursingOrderSettingsService::validTerm)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validTerm(String term) {
        return !StrUtils.isBlank(term) && term.codePointCount(0, term.length()) <= MAX_TERM_LENGTH;
    }

    // HIS 医嘱类型和名称的数据库字段长度。
    private static final int MAX_TERM_LENGTH = 255;

    private final SettingsStore settingsStore;
    private final LockExecutor lockExecutor;
}
