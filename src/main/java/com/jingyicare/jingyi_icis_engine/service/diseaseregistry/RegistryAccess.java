package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuItem;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.service.users.menu.MenuMeta;

/** 配置页只需字典。病人明细和导出必须重新核验请求科室的统计权限。 */
@Component
@RequiredArgsConstructor
public class RegistryAccess {
    /** 疾病登记与 ICU 统计共用质控菜单 24 和统计权限。 */
    public boolean canQueryQualityControl(String deptId) {
        return permissions(deptId).query();
    }

    record Permissions(boolean metadata, boolean query) {}

    Permissions permissions(String deptId) {
        if (!RegistryQuery.validDept(deptId) || "0".equals(deptId)) return NONE;
        CurrentAccount account = users.getCurrentAccount();
        if (account == null || !users.departmentExists(deptId)) return NONE;
        String id = account.rbacAcctId();
        if (UserQuery.ADMIN_ACCOUNT_ID.equals(id)) return new Permissions(true, true);
        if (!users.canAccessDept(account, deptId)) return NONE;
        boolean statistics = users.hasPermission(id, deptId, STATISTICS).getSecond();
        boolean metadata = statistics || users.hasPermission(id, deptId, CONFIGURATION).getSecond();
        return new Permissions(metadata, statistics && qualityMenuEnabled(deptId));
    }

    private boolean qualityMenuEnabled(String deptId) {
        // MenuService 的读取会补写配置。这里只在内存中核对内置项和所在菜单组。
        MenuItem fallback = MenuMeta.findBuiltinMenuItem(menus.getConfig(), QUALITY_CONTROL);
        if (fallback == null) return false;
        MenuConfigPB config;
        try {
            config = settings.getMenuConfigPB(deptId);
        } catch (SettingsStore.DecodeException e) {
            return false;
        }
        if (config == null) config = menus.getConfig();
        if (!config.getDeptId().isBlank() && !deptId.equals(config.getDeptId())) return false;
        // 科室可以重排内置菜单。移动到其他权限组后不能再沿用统计权限查患者。
        MenuConfigPB statistics = MenuConfigPB.newBuilder()
            .addAllMenuGroup(config.getMenuGroupList().stream()
                .filter(group -> group.getGroupId() == STATISTICS_GROUP).toList()).build();
        Set<Integer> groups = MenuMeta.getLeafGroupIds(statistics);
        // 旧版科室配置可能缺少新内置项；显式删除会保留该项并设置 group_id = -1。
        MenuItem selected = null;
        for (MenuItem item : config.getMenuItemList()) {
            if (item.getFunctionId() != QUALITY_CONTROL
                || item.getType() != MenuMeta.MENU_ITEM_TYPE_BUILTIN) continue;
            selected = item;
            if (groups.contains(item.getGroupId()) && item.getGroupId() > 0) break;
        }
        if (selected == null) selected = fallback;
        return !selected.getDisabled() && selected.getGroupId() > 0
            && groups.contains(selected.getGroupId());
    }

    static final Permissions NONE = new Permissions(false, false);
    private static final int STATISTICS = 4;
    private static final int CONFIGURATION = 6;
    private static final int STATISTICS_GROUP = 12;
    private static final int QUALITY_CONTROL = 24;
    private final UserQuery users;
    private final SettingsStore settings;
    private final MenuMeta menus;
}
