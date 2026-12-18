package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuItem;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.service.users.menu.MenuMeta;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

class RegistryAccessTests {
    @BeforeEach
    void setUp() {
        when(users.getCurrentAccount()).thenReturn(ACCOUNT);
        when(users.departmentExists(DEPT)).thenReturn(true);
        when(users.canAccessDept(ACCOUNT, DEPT)).thenReturn(true);
        when(users.hasPermission("a", DEPT, 4)).thenReturn(new Pair<>("", true));
        when(menus.getConfig()).thenReturn(DEFAULT);
    }

    @Test
    void rejectsUnscopedAnonymousUnknownAndOtherDepartments() {
        assertThat(access.permissions("0").query()).isFalse();
        assertThat(access.permissions(" ").metadata()).isFalse();
        assertThat(access.permissions("unknown").query()).isFalse();
        when(users.departmentExists("other")).thenReturn(true);
        assertThat(access.permissions("other").query()).isFalse();
        assertThat(access.permissions("other").metadata()).isFalse();
        when(users.getCurrentAccount()).thenReturn(null);
        assertThat(access.permissions(DEPT).query()).isFalse();
        verifyNoInteractions(settings);
    }

    @Test
    void configurationPermissionNeverGrantsAccessToPatientData() {
        assertThat(access.permissions(DEPT).query()).isTrue();
        verify(settings).getMenuConfigPB(DEPT);
        when(users.hasPermission("a", DEPT, 4)).thenReturn(new Pair<>("", false));
        when(users.hasPermission("a", DEPT, 6)).thenReturn(new Pair<>("", true));
        assertThat(access.permissions(DEPT).metadata()).isTrue();
        assertThat(access.permissions(DEPT).query()).isFalse();
        when(users.hasPermission("a", DEPT, 6)).thenReturn(new Pair<>("", false));
        assertThat(access.permissions(DEPT).metadata()).isFalse();
        verifyNoMoreInteractions(settings);
    }

    @Test
    void administratorStillNeedsASpecificExistingDepartment() {
        when(users.getCurrentAccount()).thenReturn(new CurrentAccount("admin", "1", "管理员"));
        assertThat(access.permissions(DEPT).query()).isTrue();
        assertThat(access.permissions("unknown").query()).isFalse();
        assertThat(access.permissions("0").metadata()).isFalse();
        verifyNoInteractions(settings);
    }

    @Test
    void usesDefaultsForMissingSettingsAndMissingBuiltinsWithoutSaving() {
        assertThat(access.permissions(DEPT).query()).isTrue();
        when(settings.getMenuConfigPB(DEPT)).thenReturn(
            DEFAULT.toBuilder().setDeptId(DEPT).clearMenuItem().build());
        assertThat(access.permissions(DEPT).query()).isTrue();
        when(settings.getMenuConfigPB(DEPT)).thenReturn(
            DEFAULT.toBuilder().setDeptId(DEPT).clearMenuGroup().build());
        assertThat(access.permissions(DEPT).query()).isFalse();
        verify(settings, times(3)).getMenuConfigPB(DEPT);
        verifyNoMoreInteractions(settings);
    }

    @Test
    void movingQualityOutOfStatisticsOrToANonLeafPreventsPatientQueries() {
        MenuConfigPB moved = DEFAULT.toBuilder()
            .addMenuGroup(MenuGroup.newBuilder().setGroupId(16).setIsLeafGroup(true))
            .setMenuItem(0, QUALITY.toBuilder().setGroupId(16)).build();
        when(settings.getMenuConfigPB(DEPT)).thenReturn(moved,
            DEFAULT.toBuilder().setMenuItem(0, QUALITY.toBuilder().setGroupId(12)).build());
        assertThat(access.permissions(DEPT).query()).isFalse();
        assertThat(access.permissions(DEPT).query()).isFalse();
    }

    @Test
    void deniesDisabledDeletedForeignAndCorruptMenus() {
        when(settings.getMenuConfigPB(DEPT)).thenReturn(
            DEFAULT.toBuilder().setMenuItem(0, QUALITY.toBuilder().setDisabled(true)).build(),
            DEFAULT.toBuilder().setMenuItem(0, QUALITY.toBuilder().setGroupId(-1)).build(),
            DEFAULT.toBuilder().setDeptId("other").build()
        ).thenThrow(SettingsStore.DecodeException.class);
        assertThat(access.permissions(DEPT).query()).isFalse();
        assertThat(access.permissions(DEPT).query()).isFalse();
        assertThat(access.permissions(DEPT).query()).isFalse();
        assertThat(access.permissions(DEPT).query()).isFalse();
    }

    private static final String DEPT = "icu";
    private static final CurrentAccount ACCOUNT = new CurrentAccount("a", "2", "甲");
    private static final MenuItem QUALITY = MenuItem.newBuilder()
        .setFunctionId(24).setGroupId(14).build();
    private static final MenuConfigPB DEFAULT = MenuConfigPB.newBuilder()
        .addMenuGroup(MenuGroup.newBuilder().setGroupId(12)
            .addSubGroup(MenuGroup.newBuilder().setGroupId(14).setIsLeafGroup(true)))
        .addMenuItem(QUALITY).build();
    private final UserQuery users = mock(UserQuery.class);
    private final SettingsStore settings = mock(SettingsStore.class);
    private final MenuMeta menus = mock(MenuMeta.class);
    private final RegistryAccess access = new RegistryAccess(users, settings, menus);
}
