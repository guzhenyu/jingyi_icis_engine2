package com.jingyicare.jingyi_icis_engine.service.settings.qcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.jingyicare.jingyi_icis_engine.entity.settings.SystemSettings;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.SystemSettingFunctionId;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuItem;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.settings.SystemSettingsRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.service.users.menu.MenuMeta;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class IcuQcConfigServiceTests extends TestsBase {
    @BeforeEach
    void prepare() {
        previousSettings = settingsRepo.findById(FUNCTION_ID).orElse(null);
        previousConfig = reader.getIcuQcConfigPb();
        previousLockCount = lockCount();
        jdbcTemplate.update(
            "INSERT INTO rbac_accounts(account_id, account_name) VALUES (?, ?)", ACCOUNT, ACCOUNT);
        jdbcTemplate.update("""
            INSERT INTO departments(dept_id, name, abbreviation, hospital_name)
            VALUES (?, ?, ?, ?)
            """, DEPT, DEPT, "质控设置", "测试医院");
        jdbcTemplate.update("INSERT INTO rbac_departments(dept_id, dept_name) VALUES (?, ?)",
            DEPT, DEPT);
        jdbcTemplate.update("""
            INSERT INTO rbac_accounts_departments(account_id, dept_id, primary_role_id)
            VALUES (?, ?, 2)
            """, ACCOUNT, DEPT);
        jdbcTemplate.update("""
            INSERT INTO rbac_accounts_departments_permissions(account_id, dept_id, permission_id)
            VALUES (?, ?, 6)
            """, ACCOUNT, DEPT);
        authenticate();
    }

    @AfterEach
    void cleanUp() {
        try {
            // 保留测试前已经存在的配置和锁。
            settingsRepo.deleteById(FUNCTION_ID);
            if (previousSettings != null) settingsRepo.save(previousSettings);
            if (previousLockCount == 0) {
                jdbcTemplate.update(
                    "DELETE FROM app_transaction_locks WHERE resource_key = ?", KEY);
            }
            jdbcTemplate.update("DELETE FROM dept_system_settings WHERE dept_id = ?", DEPT);
            jdbcTemplate.update(
                "DELETE FROM rbac_accounts_departments_permissions WHERE account_id = ?", ACCOUNT);
            jdbcTemplate.update(
                "DELETE FROM rbac_accounts_departments WHERE account_id = ?", ACCOUNT);
            jdbcTemplate.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
            jdbcTemplate.update("DELETE FROM departments WHERE dept_id = ?", DEPT);
            jdbcTemplate.update("DELETE FROM rbac_accounts WHERE account_id = ?", ACCOUNT);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void readsCurrentConfigAndRejectsInvalidUpdatesWithoutLocks() {
        GetIqcConfigResp response = service.getIqcConfig("{}");
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(response.getIqcConfig()).isEqualTo(previousConfig);
        assertThat(response.getDefaultConfig().getItemCount()).isEqualTo(19);
        assertThat(response.getVersion()).isNotBlank();
        assertThat(service.getIqcConfig("{").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        for (String payload : List.of("{", "{}")) {
            assertThat(service.updateIqcConfig(payload).getRt().getCode())
                .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        }
        SecurityContextHolder.clearContext();
        assertThat(service.updateIqcConfig(request(changedConfig(35))).getRt().getCode())
            .isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        assertThat(reader.getIcuQcConfigPb()).isEqualTo(previousConfig);
        assertThat(lockCount()).isEqualTo(previousLockCount);
    }

    @Test
    void requiresConfigurationPermissionAndAnEnabledMenuInTheSameDepartment() {
        String payload = request(changedConfig(47));
        MenuConfigPB menu = menus.getConfig().toBuilder().setDeptId(DEPT).build();
        int index = MenuMeta.findMenuItemIndex(menu, 55);
        for (MenuItem item : List.of(menu.getMenuItem(index).toBuilder().setDisabled(true).build(),
            menu.getMenuItem(index).toBuilder().setGroupId(-1).build(),
            menu.getMenuItem(index).toBuilder().setGroupId(12).build())) {
            store.saveMenuConfigPB(
                DEPT, menu.toBuilder().setMenuItem(index, item).build(), ACCOUNT);
            assertDenied(payload);
        }
        store.saveMenuConfigPB(DEPT, menu.toBuilder().removeMenuItem(index).build(), ACCOUNT);
        assertThat(service.getIqcConfig("{}").getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(MenuMeta.findMenuItemIndex(store.getMenuConfigPB(DEPT), 55)).isEqualTo(-1);

        jdbcTemplate.update(
            "DELETE FROM rbac_accounts_departments_permissions WHERE account_id = ?", ACCOUNT);
        assertDenied(payload);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(UserQuery.ADMIN_ACCOUNT_ID, "", List.of()));
        assertOk(service.updateIqcConfig(payload));
    }

    private void assertDenied(String payload) {
        assertThat(service.getIqcConfig("{}").getRt().getCode())
            .isEqualTo(StatusCode.NO_PERMISSION_TO_OPERATE_VALUE);
        assertThat(service.updateIqcConfig(payload).getRt().getCode())
            .isEqualTo(StatusCode.NO_PERMISSION_TO_OPERATE_VALUE);
        assertThat(lockCount()).isEqualTo(previousLockCount);
    }

    @Test
    void rejectsPartialAndUnversionedDraftsAndPreservesTheWinnerOfAConflict() {
        String stale = request(changedConfig(67));
        assertThat(service.updateIqcConfig(request(IcuQcConfigPB.getDefaultInstance()))
            .getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        String unversioned = ProtoUtils.protoToJson(UpdateIqcConfigReq.newBuilder()
            .setIqcConfig(changedConfig(68)).build());
        assertThat(service.updateIqcConfig(unversioned).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(lockCount()).isEqualTo(previousLockCount);
        IcuQcConfigPB winner = changedConfig(69);
        assertOk(service.updateIqcConfig(request(winner)));
        assertThat(service.updateIqcConfig(stale).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(reader.getReportConfig()).contains(winner);
    }

    @Test
    void savesGlobalConfigAndMakesItAvailableToExistingServiceInstances() {
        IcuQcConfigService secondService = newService(executor);
        assertThat(reader.getIcuQcConfigPb()).isEqualTo(previousConfig);
        IcuQcConfigPB config = changedConfig(35);

        assertOk(service.updateIqcConfig(request(config)));

        SystemSettings stored = settingsRepo.findById(FUNCTION_ID).orElseThrow();
        assertThat(ProtoUtils.decodeIcuQcConfig(stored.getSettingsPb())).isEqualTo(config);
        assertThat(stored.getFunctionName()).isEqualTo("GET_IQC_CONFIG");
        assertThat(stored.getModifiedBy()).isEqualTo(ACCOUNT);
        assertThat(stored.getModifiedAt()).isNotNull();
        assertThat(service.getIqcConfig("{}").getIqcConfig()).isEqualTo(config);
        assertThat(reader.getIcuQcConfigPb()).isEqualTo(config);
        assertThat(secondService.getIqcConfig("{}").getIqcConfig()).isEqualTo(config);
        assertThat(lockCount()).isEqualTo(1);
    }

    @Test
    void savesAndClearsPathogenTrialWithoutChangingOtherSettings() {
        IcuQcConfigPB.Builder next = previousConfig.toBuilder();
        next.getPreAntibioticPathogenTestRateBuilder().clear()
            .addPathogenTestKeyword(" 培养 ").addPathogenTestKeyword("培养")
            .addExcludedPathogenTestKeyword("污染").addAntibioticOrderKeyword("  ")
            .addAntibioticOrderKeyword("青霉素").addSystemicAdministrationRouteCode("IV");
        assertOk(service.updateIqcConfig(request(next.build())));
        next.getPreAntibioticPathogenTestRateBuilder().clearPathogenTestKeyword()
            .addPathogenTestKeyword("培养").clearAntibioticOrderKeyword()
            .addAntibioticOrderKeyword("青霉素");
        assertThat(reader.getIcuQcConfigPb()).isEqualTo(next.build());
        assertThat(ProtoUtils.protoToJson(service.getIqcConfig("{}")))
            .contains("pathogenTestKeyword", "antibioticOrderKeyword",
                "excludedPathogenTestKeyword", "systemicAdministrationRouteCode");
        next.getPreAntibioticPathogenTestRateBuilder().clear();
        assertOk(service.updateIqcConfig(request(next.build())));
        assertThat(reader.getIcuQcConfigPb()).isEqualTo(next.build());
    }

    @Test
    void preservesIndependentTrialSettingsAndRejectsConflictingVentilatorRules() {
        IcuQcConfigPB.Builder next = previousConfig.toBuilder();
        next.getArdsPronePositionRateBuilder().addMonitoringPositiveValue(" 是 ");
        next.getUnplannedExtubationRateBuilder().addTubeNameKeyword(" 经口 ");
        next.getReintubationWithin48HRateBuilder().addTubeNameKeyword("经鼻");
        next.getVapIncidenceRateBuilder().addMonitoringParamCode("V");
        next.getVapIncidenceRateBuilder().addInvasiveModeRuleBuilder()
            .setMonitoringParamCode(" V ").addInvasiveModeValue(" A ").addInvasiveModeValue("A");
        assertThat(service.updateIqcConfig(request(next.build())).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(lockCount()).isEqualTo(previousLockCount);
        next.getVapIncidenceRateBuilder().getInvasiveModeRuleBuilder(0)
            .setMonitoringParamCode(" T ");
        next.getCrbsiIncidenceRateBuilder().getDiagnosisBuilder().addDiseaseCode(" B ");
        next.getBrainInjuryConsciousnessAssessmentRateBuilder().addScoreGroupCode(" G ");
        next.getEnteralNutritionWithin48HRateBuilder().addEnteralAdministrationRouteCode(" EN ");
        assertOk(service.updateIqcConfig(request(next.build())));

        IcuQcConfigPB saved = reader.getReportConfig().orElseThrow();
        assertThat(saved.getArdsPronePositionRate().getMonitoringPositiveValue(0)).isEqualTo("是");
        assertThat(saved.getUnplannedExtubationRate().getTubeNameKeyword(0)).isEqualTo("经口");
        assertThat(saved.getReintubationWithin48HRate().getTubeNameKeyword(0)).isEqualTo("经鼻");
        assertThat(saved.getVapIncidenceRate().getInvasiveModeRule(0).getMonitoringParamCode())
            .isEqualTo("T");
        assertThat(saved.getVapIncidenceRate().getInvasiveModeRule(0).getInvasiveModeValueList())
            .containsExactly("A");
        assertThat(saved.getCrbsiIncidenceRate().getDiagnosis().getDiseaseCode(0)).isEqualTo("B");
        assertThat(saved.getBrainInjuryConsciousnessAssessmentRate().getScoreGroupCode(0))
            .isEqualTo("G");
        assertThat(saved.getEnteralNutritionWithin48HRate().getEnteralAdministrationRouteCode(0))
            .isEqualTo("EN");
    }

    @Test
    void savesAndClearsLactateCodesThroughQualityControlConfig() {
        IcuQcConfigService second = newService(executor);
        IcuQcConfigPB.Builder config = previousConfig.toBuilder();
        config.getSepsisSepticShockDiagnosisBuilder().clearLacExternalParamCode()
            .addLacExternalParamCode("LAC_B").addLacExternalParamCode("LAC_A");
        String payload = request(config.build());
        assertThat(payload).contains("lacExternalParamCode");
        assertOk(service.updateIqcConfig(payload));
        assertThat(second.getIqcConfig("{}").getIqcConfig().getSepsisSepticShockDiagnosis()
            .getLacExternalParamCodeList()).containsExactly("LAC_B", "LAC_A");

        config.getSepsisSepticShockDiagnosisBuilder().clearLacExternalParamCode();
        assertOk(second.updateIqcConfig(request(config.build())));
        assertThat(service.getIqcConfig("{}").getIqcConfig()).isEqualTo(config.build());
        SystemSettings stored = settingsRepo.findById(FUNCTION_ID).orElseThrow();
        assertThat(ProtoUtils.decodeIcuQcConfig(stored.getSettingsPb())
            .getSepsisSepticShockDiagnosis().getLacExternalParamCodeList()).isEmpty();
    }

    @Test
    void readsExternalChangesAndFallsBackWhenStoredConfigIsInvalidOrMissing() {
        settingsRepo.deleteById(FUNCTION_ID);
        IcuQcConfigPB defaults = reader.getIcuQcConfigPb();
        IcuQcConfigPB config = defaults.toBuilder().setSepsisSepticShockDiagnosis(
            defaults.getSepsisSepticShockDiagnosis().toBuilder().setAgeLowerBound(53)).build();
        SystemSettings stored = SystemSettings.builder().functionId(FUNCTION_ID)
            .functionName("GET_IQC_CONFIG").settingsPb(ProtoUtils.encodeIcuQcConfig(config))
            .modifiedAt(LocalDateTime.now()).modifiedBy(ACCOUNT).build();
        settingsRepo.save(stored);
        assertThat(reader.getIcuQcConfigPb()).isEqualTo(config);

        String payload = request(changedConfig(45));
        stored.setSettingsPb("invalid!");
        settingsRepo.save(stored);
        assertThat(reader.getIcuQcConfigPb()).isEqualTo(defaults);
        assertThat(reader.getReportConfig()).isEmpty();
        assertThat(service.getIqcConfig("{}").getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(lockCount()).isEqualTo(previousLockCount);
        assertThat(service.updateIqcConfig(payload).getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(settingsRepo.findById(FUNCTION_ID).orElseThrow().getSettingsPb())
            .isEqualTo("invalid!");

        settingsRepo.deleteById(FUNCTION_ID);
        assertThat(service.getIqcConfig("{}").getIqcConfig()).isEqualTo(defaults);
    }

    @Test
    void concurrentFirstUpdatesAcrossInstancesWaitForSameDatabaseLock() throws Exception {
        settingsRepo.deleteById(FUNCTION_ID);
        IcuQcConfigService secondService = newService(executor);
        IcuQcConfigPB firstConfig = changedConfig(37);
        IcuQcConfigPB secondConfig = changedConfig(38);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = pool.submit(() -> executor.execute(List.of(KEY), () -> {
                locked.countDown();
                await(release);
                return null;
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS));
            Future<GenericResp> first = pool.submit(
                () -> authenticated(() -> service.updateIqcConfig(request(firstConfig))));
            Future<GenericResp> second = pool.submit(
                () -> authenticated(() -> secondService.updateIqcConfig(request(secondConfig))));
            assertTrue(waitUntil(() -> jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%app_transaction_locks%'
                """, Integer.class) == 2), "两个实例应等待同一个数据库业务锁");
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            assertThat(List.of(first.get(15, TimeUnit.SECONDS).getRt().getCode(),
                second.get(15, TimeUnit.SECONDS).getRt().getCode()))
                .containsExactlyInAnyOrder(
                    StatusCode.OK_VALUE, StatusCode.INVALID_PARAM_VALUE_VALUE);

            SystemSettings stored = settingsRepo.findById(FUNCTION_ID).orElseThrow();
            IcuQcConfigPB actual = ProtoUtils.decodeIcuQcConfig(stored.getSettingsPb());
            assertThat(actual).isIn(firstConfig, secondConfig);
            assertThat(reader.getIcuQcConfigPb()).isEqualTo(actual);
            assertThat(secondService.getIqcConfig("{}").getIqcConfig()).isEqualTo(actual);
            assertThat(lockCount()).isEqualTo(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedCommitKeepsPreviousCommittedConfig() {
        LockExecutor failingExecutor = new LockExecutor(transactionManager, jdbcTemplate) {
            @Override
            public <T> T execute(Collection<String> keys, Supplier<T> action) {
                return super.execute(keys, () -> {
                    T result = action.get();
                    TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void beforeCommit(boolean readOnly) {
                                throw new IllegalStateException("提交配置失败");
                            }
                        });
                    return result;
                });
            }
        };
        IcuQcConfigService failingService = newService(failingExecutor);
        IcuQcConfigPB original = reader.getIcuQcConfigPb();

        assertThrows(IllegalStateException.class,
            () -> failingService.updateIqcConfig(request(changedConfig(39))));

        assertThat(reader.getIcuQcConfigPb()).isEqualTo(original);
        assertThat(settingsRepo.findById(FUNCTION_ID).orElse(null)).isEqualTo(previousSettings);
        assertThat(lockCount()).isEqualTo(previousLockCount);
    }

    @Test
    void olderRequestReturningAfterNewerCommitDoesNotRevertConfig() throws Exception {
        CountDownLatch firstCommitted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger commits = new AtomicInteger();
        LockExecutor pausingExecutor = new LockExecutor(transactionManager, jdbcTemplate) {
            @Override
            public <T> T execute(Collection<String> keys, Supplier<T> action) {
                T result = super.execute(keys, action);
                if (commits.incrementAndGet() == 1) {
                    firstCommitted.countDown();
                    await(releaseFirst);
                }
                return result;
            }
        };
        IcuQcConfigService localService = newService(pausingExecutor);
        IcuQcConfigPB firstConfig = changedConfig(41);
        IcuQcConfigPB secondConfig = changedConfig(43);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<GenericResp> first = pool.submit(
                () -> authenticated(() -> localService.updateIqcConfig(request(firstConfig))));
            assertTrue(firstCommitted.await(10, TimeUnit.SECONDS));
            Future<GenericResp> second = pool.submit(
                () -> authenticated(() -> localService.updateIqcConfig(request(secondConfig))));
            // 第一个请求已提交但尚未返回，第二个请求仍可提交并立即被读取。
            assertOk(second.get(15, TimeUnit.SECONDS));
            assertThat(reader.getIcuQcConfigPb()).isEqualTo(secondConfig);
            releaseFirst.countDown();
            assertOk(first.get(15, TimeUnit.SECONDS));

            assertThat(reader.getIcuQcConfigPb()).isEqualTo(secondConfig);
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    private IcuQcConfigService newService(LockExecutor lockExecutor) {
        return new IcuQcConfigService(
            proto, reader, store, users, menus, lockExecutor);
    }

    private IcuQcConfigPB changedConfig(int age) {
        return previousConfig.toBuilder().setSepsisSepticShockDiagnosis(
            previousConfig.getSepsisSepticShockDiagnosis().toBuilder().setAgeLowerBound(age))
            .build();
    }

    private String request(IcuQcConfigPB config) {
        return ProtoUtils.protoToJson(UpdateIqcConfigReq.newBuilder().setIqcConfig(config)
            .setExpectedVersion(service.getIqcConfig("{}").getVersion()).build());
    }

    private int lockCount() {
        return jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM app_transaction_locks WHERE resource_key = ?",
            Integer.class, KEY);
    }

    private void assertOk(GenericResp response) {
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private GenericResp authenticated(Supplier<GenericResp> action) {
        authenticate();
        try {
            return action.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(ACCOUNT, "", List.of()));
    }

    private void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "等待释放配置更新超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private boolean waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(50);
        }
        return false;
    }

    private static final int FUNCTION_ID = SystemSettingFunctionId.GET_IQC_CONFIG_VALUE;
    private static final String KEY = LockKeys.systemSettings(FUNCTION_ID);
    private static final String DEPT = "qc-cfg-test";
    private static final String ACCOUNT = "icu-qc-config-tests-user";
    private SystemSettings previousSettings;
    private IcuQcConfigPB previousConfig;
    private int previousLockCount;

    @Autowired private IcuQcConfigService service;
    @Autowired private LockExecutor executor;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ProtoConfig proto;
    @Autowired private IcuQcConfigReader reader;
    @Autowired private SettingsStore store;
    @Autowired private MenuMeta menus;
    @Autowired private SystemSettingsRepository settingsRepo;
    @Autowired private UserQuery users;
}
