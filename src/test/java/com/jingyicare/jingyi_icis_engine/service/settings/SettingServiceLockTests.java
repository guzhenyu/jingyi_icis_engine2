package com.jingyicare.jingyi_icis_engine.service.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.reports.DragableFormTemplate;
import com.jingyicare.jingyi_icis_engine.entity.settings.DeptSystemSettings;
import com.jingyicare.jingyi_icis_engine.entity.settings.DeptSystemSettingsId;
import com.jingyicare.jingyi_icis_engine.entity.settings.SystemSettings;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkPagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.reports.DragableFormTemplateRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.DeptSystemSettingsRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.SystemSettingsRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkTemplateReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class SettingServiceLockTests extends TestsBase {
    @BeforeEach
    void prepare() {
        cleanDepartment();
        jdbcTemplate.update(
            "INSERT INTO rbac_departments(dept_id, dept_name) VALUES (?, ?)", DEPT_ID, DEPT_ID);
        jdbcTemplate.update(
            "INSERT INTO rbac_accounts(account_id, account_name) VALUES (?, ?)", ACCOUNT, ACCOUNT);
        previousLogo = systemSettingsRepo.findById(LOGO_FUNCTION_ID).orElse(null);
        logoLockExisted = lockCount(LockKeys.systemSettings(LOGO_FUNCTION_ID)) > 0;
        authenticate();
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        cleanDepartment();
        systemSettingsRepo.deleteById(LOGO_FUNCTION_ID);
        if (previousLogo != null) systemSettingsRepo.save(previousLogo);
        if (!logoLockExisted) {
            jdbcTemplate.update("DELETE FROM app_transaction_locks WHERE resource_key = ?",
                LockKeys.systemSettings(LOGO_FUNCTION_ID));
        }
    }

    @Test
    void updatesAllRequestedSettingsInOneTransaction() {
        AppSettingsPB original = service.getAppSettingsForService(DEPT_ID);
        AppSettingsPB settings = AppSettingsPB.newBuilder()
            .setEnableMedicationSpeed(!original.getEnableMedicationSpeed())
            .setHeadCustomTimeGraceMinutes(7).setTailCustomTimeGraceMinutes(13)
            .setHourlyApproxSeconds(720).setParamApproxSeconds(1500)
            .addParamCodeToApprox("nibp_s")
            .setNursingRecordOverwriteCreatedBy(true).setScoreAllowEditRecordedBy(true)
            .setJfkUseNativePrint(true).setPrintAgentIpPort("10.0.0.8:9123")
            .setCheckFutureTime(true).setEnableCa(true).build();

        assertOk(updateApp(settings,
            AppSettingTypeEnum.AST_HEAD_CUSTOM_TIME_GRACE_MINUTES,
            AppSettingTypeEnum.AST_TAIL_CUSTOM_TIME_GRACE_MINUTES,
            AppSettingTypeEnum.AST_HOURLY_APPROX_SECONDS,
            AppSettingTypeEnum.AST_PARAM_APPROX_SECONDS,
            AppSettingTypeEnum.AST_PARAM_CODE_TO_APPROX,
            AppSettingTypeEnum.AST_NURSING_RECORD_OVERWRITE_CREATED_BY,
            AppSettingTypeEnum.AST_SCORE_ALLOW_EDIT_RECORDED_BY,
            AppSettingTypeEnum.AST_GENERAL, AppSettingTypeEnum.AST_ENABLE_CA));

        AppSettingsPB actual = service.getAppSettingsForService(DEPT_ID);
        assertThat(actual).isEqualTo(settings.toBuilder()
            .setEnableMedicationSpeed(original.getEnableMedicationSpeed())
            .setAdminRateDecimalPlaces(original.getAdminRateDecimalPlaces())
            .build());
        assertThat(jdbcTemplate.queryForList("""
            SELECT function_id FROM dept_system_settings WHERE dept_id = ? ORDER BY function_id
            """, Integer.class, DEPT_ID)).containsExactly(8, 9, 10, 11);
        for (int functionId : List.of(8, 9, 10, 11)) {
            assertThat(lockCount(LockKeys.deptSystemSettings(DEPT_ID, functionId))).isEqualTo(1);
        }
    }

    @Test
    void nursingSettingsReturnDefaultsAndPersistUpdatesWithMetadata() {
        assertThat(service.getNursingRecordSettings(DEPT_ID))
            .isEqualTo(NursingRecordSettingsPB.getDefaultInstance());
        var type = AppSettingTypeEnum.AST_NURSING_RECORD_OVERWRITE_CREATED_BY;
        assertOk(updateApp(AppSettingsPB.newBuilder()
            .setNursingRecordOverwriteCreatedBy(true).build(), type));
        assertThat(service.getNursingRecordSettings(DEPT_ID).getEnableUpdatingCreatedBy()).isTrue();

        var id = new DeptSystemSettingsId(
            DEPT_ID, SystemSettingFunctionId.GET_DEPT_NURSING_RECORD_SETTINGS_VALUE);
        var created = deptSettingsRepo.findById(id).orElseThrow();
        assertThat(created.getModifiedBy()).isEqualTo(ACCOUNT);
        assertThat(created.getModifiedAt()).isNotNull();

        LocalDateTime oldTime = LocalDateTime.of(2020, 1, 1, 0, 0);
        created.setModifiedAt(oldTime);
        created.setModifiedBy("previous-user");
        deptSettingsRepo.save(created);
        assertOk(updateApp(AppSettingsPB.getDefaultInstance(), type));

        assertThat(service.getNursingRecordSettings(DEPT_ID).getEnableUpdatingCreatedBy())
            .isFalse();
        var updated = deptSettingsRepo.findById(id).orElseThrow();
        assertThat(updated.getModifiedBy()).isEqualTo(ACCOUNT);
        assertThat(updated.getModifiedAt()).isAfter(oldTime);
        assertThat(departmentSettingsCount()).isEqualTo(1);
    }

    @Test
    void scoreSettingsReturnDefaultsAndPersistUpdatesWithMetadata() {
        int functionId = SystemSettingFunctionId.GET_DEPT_NURSING_SCORE_SETTINGS_VALUE;
        String key = LockKeys.deptSystemSettings(DEPT_ID, functionId);
        assertThat(service.getDeptScoreSettings(DEPT_ID))
            .isEqualTo(ScoreSettingsPB.getDefaultInstance());
        assertThat(lockCount(key)).isZero();
        assertThat(departmentSettingsCount()).isZero();

        var settings = ScoreSettingsPB.newBuilder().setDeptId(DEPT_ID)
            .setAllowEditRecordedBy(true).build();
        service.setDeptScoreSettings(DEPT_ID, settings, ACCOUNT);
        assertThat(service.getDeptScoreSettings(DEPT_ID)).isEqualTo(settings);
        var id = new DeptSystemSettingsId(DEPT_ID, functionId);
        var created = deptSettingsRepo.findById(id).orElseThrow();
        assertThat(created.getModifiedBy()).isEqualTo(ACCOUNT);
        assertThat(created.getModifiedAt()).isNotNull();
        assertThat(lockCount(key)).isEqualTo(1);

        LocalDateTime oldTime = LocalDateTime.of(2020, 1, 1, 0, 0);
        created.setModifiedAt(oldTime);
        created.setModifiedBy("previous-user");
        deptSettingsRepo.save(created);
        var updatedSettings = settings.toBuilder().setAllowEditRecordedBy(false).build();
        service.setDeptScoreSettings(DEPT_ID, updatedSettings, ACCOUNT);

        var updated = deptSettingsRepo.findById(id).orElseThrow();
        assertThat(service.getDeptScoreSettings(DEPT_ID)).isEqualTo(updatedSettings);
        assertThat(updated.getModifiedBy()).isEqualTo(ACCOUNT);
        assertThat(updated.getModifiedAt()).isAfter(oldTime);
        assertThat(departmentSettingsCount()).isEqualTo(1);

        updated.setSettingsPb("invalid-base64");
        deptSettingsRepo.save(updated);
        assertThat(service.getDeptScoreSettings(DEPT_ID))
            .isEqualTo(ScoreSettingsPB.getDefaultInstance());
        assertThat(deptSettingsRepo.findById(id).orElseThrow().getSettingsPb())
            .isEqualTo("invalid-base64");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directAndAppScoreSettingsUpdatesShareTheSameLock(boolean settingsExist) throws Exception {
        if (settingsExist) {
            service.setDeptScoreSettings(DEPT_ID, ScoreSettingsPB.getDefaultInstance(), ACCOUNT);
        }
        var settings = ScoreSettingsPB.newBuilder().setDeptId(DEPT_ID)
            .setAllowEditRecordedBy(true).build();
        String key = LockKeys.deptSystemSettings(
            DEPT_ID, SystemSettingFunctionId.GET_DEPT_NURSING_SCORE_SETTINGS_VALUE);

        runContendingUpdates(key, () -> {
            service.setDeptScoreSettings(DEPT_ID, settings, ACCOUNT);
            return GenericResp.getDefaultInstance();
        }, () -> updateApp(AppSettingsPB.newBuilder().setScoreAllowEditRecordedBy(true).build(),
            AppSettingTypeEnum.AST_SCORE_ALLOW_EDIT_RECORDED_BY));

        assertThat(service.getDeptScoreSettings(DEPT_ID)).isEqualTo(settings);
        assertThat(departmentSettingsCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentGeneralAndCaUpdatesPreserveBothChanges(boolean settingsExist) throws Exception {
        if (settingsExist) {
            assertOk(updateApp(AppSettingsPB.getDefaultInstance(), AppSettingTypeEnum.AST_GENERAL));
        }
        var general = AppSettingsPB.newBuilder().setJfkUseNativePrint(true)
            .setPrintAgentIpPort("10.0.0.8:9123").setCheckFutureTime(true).build();
        var ca = AppSettingsPB.newBuilder().setEnableCa(true).build();

        runContendingUpdates(LockKeys.deptSystemSettings(DEPT_ID, 11),
            () -> updateApp(general, AppSettingTypeEnum.AST_GENERAL),
            () -> updateApp(ca, AppSettingTypeEnum.AST_ENABLE_CA));

        var actual = service.getAppSettingsForService(DEPT_ID);
        assertThat(actual.getJfkUseNativePrint()).isTrue();
        assertThat(actual.getPrintAgentIpPort()).isEqualTo("10.0.0.8:9123");
        assertThat(actual.getCheckFutureTime()).isTrue();
        assertThat(actual.getEnableCa()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void monitoringUpdatesPreserveOtherSettings(boolean settingsExist) throws Exception {
        if (settingsExist) {
            assertOk(updateApp(AppSettingsPB.getDefaultInstance(),
                AppSettingTypeEnum.AST_HEAD_CUSTOM_TIME_GRACE_MINUTES));
        }
        assertThat(service.getAppSettingsForService(DEPT_ID).getKeepInputPrecision()).isFalse();

        AppSettingsPB head = AppSettingsPB.newBuilder().setHeadCustomTimeGraceMinutes(7).build();
        AppSettingsPB tailPrecisionAndApprox = AppSettingsPB.newBuilder()
            .setTailCustomTimeGraceMinutes(13).setKeepInputPrecision(true)
            .setHourlyApproxSeconds(720).build();
        runContendingUpdates(
            LockKeys.deptSystemSettings(DEPT_ID, SettingsStore.GET_DEPT_MONITORING_SETTINGS),
            () -> updateApp(head, AppSettingTypeEnum.AST_HEAD_CUSTOM_TIME_GRACE_MINUTES),
            () -> updateApp(tailPrecisionAndApprox,
                AppSettingTypeEnum.AST_TAIL_CUSTOM_TIME_GRACE_MINUTES,
                AppSettingTypeEnum.AST_KEEP_INPUT_PRECISION,
                AppSettingTypeEnum.AST_HOURLY_APPROX_SECONDS));

        AppSettingsPB actual = service.getAppSettingsForService(DEPT_ID);
        assertThat(actual.getHeadCustomTimeGraceMinutes()).isEqualTo(7);
        assertThat(actual.getTailCustomTimeGraceMinutes()).isEqualTo(13);
        assertThat(actual.getKeepInputPrecision()).isTrue();

        AppSettingsPB tail = AppSettingsPB.newBuilder().setTailCustomTimeGraceMinutes(19).build();
        assertOk(updateApp(tail, AppSettingTypeEnum.AST_TAIL_CUSTOM_TIME_GRACE_MINUTES));
        assertThat(service.getAppSettingsForService(DEPT_ID).getKeepInputPrecision()).isTrue();

        assertOk(updateApp(AppSettingsPB.getDefaultInstance(),
            AppSettingTypeEnum.AST_KEEP_INPUT_PRECISION));
        AppSettingsPB cleared = service.getAppSettingsForService(DEPT_ID);
        assertThat(cleared.getHeadCustomTimeGraceMinutes()).isEqualTo(7);
        assertThat(cleared.getTailCustomTimeGraceMinutes()).isEqualTo(19);
        assertThat(cleared.getKeepInputPrecision()).isFalse();
        assertThat(cleared.getHourlyApproxSeconds()).isEqualTo(720);
    }

    @Test
    void monitoringApproximationSettingsUseDefaultsAndSupportPartialUpdates() {
        String request = ProtoUtils.protoToJson(GetAppSettingsReq.newBuilder()
            .setDeptId(DEPT_ID).build());
        AppSettingsPB defaults = service.getAppSettings(request).getSettings();
        assertThat(defaults.getHourlyApproxSeconds()).isEqualTo(600);
        assertThat(defaults.getParamApproxSeconds()).isEqualTo(1800);
        assertThat(defaults.getParamCodeToApproxList())
            .containsExactly("nibp_s", "nibp_d", "nibp_m");

        AppSettingsPB custom = AppSettingsPB.newBuilder().setHourlyApproxSeconds(90)
            .setParamApproxSeconds(1200)
            .addAllParamCodeToApprox(List.of(" spo2 ", "spo2", " ", "hr"))
            .build();
        assertOk(updateApp(custom, AppSettingTypeEnum.AST_HOURLY_APPROX_SECONDS,
            AppSettingTypeEnum.AST_PARAM_APPROX_SECONDS,
            AppSettingTypeEnum.AST_PARAM_CODE_TO_APPROX));

        AppSettingsPB saved = service.getAppSettings(request).getSettings();
        assertThat(saved.getHourlyApproxSeconds()).isEqualTo(90);
        assertThat(saved.getParamApproxSeconds()).isEqualTo(1200);
        assertThat(saved.getParamCodeToApproxList()).containsExactly("spo2", "hr");

        assertOk(updateApp(AppSettingsPB.newBuilder().setParamApproxSeconds(-1).build(),
            AppSettingTypeEnum.AST_PARAM_APPROX_SECONDS));
        AppSettingsPB partialReset = service.getAppSettings(request).getSettings();
        assertThat(partialReset.getHourlyApproxSeconds()).isEqualTo(90);
        assertThat(partialReset.getParamApproxSeconds()).isEqualTo(1800);
        assertThat(partialReset.getParamCodeToApproxList()).containsExactly("spo2", "hr");

        assertOk(updateApp(AppSettingsPB.getDefaultInstance(),
            AppSettingTypeEnum.AST_HOURLY_APPROX_SECONDS,
            AppSettingTypeEnum.AST_PARAM_CODE_TO_APPROX));
        assertThat(service.getAppSettings(request).getSettings()).isEqualTo(defaults);
    }

    @Test
    void concurrentFirstArchiveUpdatesBothSucceed() throws Exception {
        var template = templates.save(DragableFormTemplate.builder().deptId(DEPT_ID)
            .name("病室报告").isDeleted(false).templatePb(ProtoUtils.encodeJfkTemplate(
                JfkTemplatePB.newBuilder().addPages(JfkPagePB.newBuilder()).build())).build());
        var request = ProtoUtils.protoToJson(UpdateArchiveConfigReq.newBuilder()
            .setSettings(DeptArchiveSettings.newBuilder().setDeptId(DEPT_ID)
                .setWardReportTemplateId(template.getId())).build());

        runContendingUpdates(LockKeys.deptSystemSettings(DEPT_ID, 14),
            () -> service.updateArchiveConfig(request), () -> service.updateArchiveConfig(request));

        var requestToRead = GetArchiveConfigReq.newBuilder().setDeptId(DEPT_ID).build();
        var actual = service.getArchiveConfig(ProtoUtils.protoToJson(requestToRead));
        assertThat(actual.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(actual.getSettings().getWardReportTemplateId()).isEqualTo(template.getId());
        assertThat(departmentSettingsCount()).isEqualTo(1);
    }

    @Test
    void concurrentFirstLogoUpdatesBothSucceed() throws Exception {
        systemSettingsRepo.deleteById(LOGO_FUNCTION_ID);
        var first = ProtoUtils.protoToJson(UpdateLogoReq.newBuilder()
            .setCustomLogoB64("  Zmlyc3Q=  ").build());
        var second = ProtoUtils.protoToJson(UpdateLogoReq.newBuilder()
            .setCustomLogoB64("  c2Vjb25k  ").build());

        runContendingUpdates(LockKeys.systemSettings(LOGO_FUNCTION_ID),
            () -> service.updateLogo(first), () -> service.updateLogo(second));

        var actual = systemSettingsRepo.findById(LOGO_FUNCTION_ID).orElseThrow();
        assertThat(actual.getSettingsPb()).isIn("Zmlyc3Q=", "c2Vjb25k");
        assertThat(actual.getModifiedBy()).isEqualTo(ACCOUNT);
        assertThat(actual.getFunctionName()).isEqualTo("GET_APP_LOGO");
    }

    @Test
    void failedLaterSettingRollsBackEarlierSettingAndNewLocks() {
        SettingsStore failingStore = mock(SettingsStore.class, delegatesTo(settingsStore));
        doAnswer(invocation -> {
            assertThat(settingsStore.getDeptMonitoringSettingsPB(DEPT_ID)
                .getHeadCustomTimePointGraceMinutes()).isEqualTo(7);
            throw new IllegalStateException("保存护理记录设置失败");
        }).when(failingStore).saveNursingRecordSettingsPB(eq(DEPT_ID), any(), eq(ACCOUNT));
        SettingService failingService = new SettingService(protoConfig, users, failingStore,
            new JfkTemplateReader(templates), executor);
        UpdateAppSettingsReq request = UpdateAppSettingsReq.newBuilder().setDeptId(DEPT_ID)
            .addChangedType(AppSettingTypeEnum.AST_HEAD_CUSTOM_TIME_GRACE_MINUTES)
            .addChangedType(AppSettingTypeEnum.AST_NURSING_RECORD_OVERWRITE_CREATED_BY)
            .setSettings(AppSettingsPB.newBuilder().setHeadCustomTimeGraceMinutes(7)
                .setNursingRecordOverwriteCreatedBy(true)).build();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> failingService.updateAppSettings(ProtoUtils.protoToJson(request)));

        assertThat(failure).hasMessage("保存护理记录设置失败");
        assertThat(departmentSettingsCount()).isZero();
        assertThat(lockCount(LockKeys.deptSystemSettings(
            DEPT_ID, SettingsStore.GET_DEPT_MONITORING_SETTINGS))).isZero();
        assertThat(lockCount(LockKeys.deptSystemSettings(
            DEPT_ID, SettingsStore.GET_DEPT_NURSING_RECORD_SETTINGS))).isZero();
    }

    @Test
    void failedGeneralSettingRollsBackNursingAndScoreSettingsTogether() {
        var failingRepository = mock(DeptSystemSettingsRepository.class,
            delegatesTo(deptSettingsRepo));
        doAnswer(invocation -> {
            DeptSystemSettings entity = invocation.getArgument(0);
            if (entity.getId().getFunctionId()
                == SystemSettingFunctionId.GET_DEPT_APP_SETTINGS_VALUE
            ) {
                throw new IllegalStateException("保存通用设置失败");
            }
            return deptSettingsRepo.save(entity);
        }).when(failingRepository).save(any(DeptSystemSettings.class));
        SettingService failingService = new SettingService(protoConfig, users,
            new SettingsStore(failingRepository, systemSettingsRepo, context, protoConfig),
            new JfkTemplateReader(templates), executor);
        var request = UpdateAppSettingsReq.newBuilder().setDeptId(DEPT_ID)
            .addChangedType(AppSettingTypeEnum.AST_NURSING_RECORD_OVERWRITE_CREATED_BY)
            .addChangedType(AppSettingTypeEnum.AST_SCORE_ALLOW_EDIT_RECORDED_BY)
            .addChangedType(AppSettingTypeEnum.AST_GENERAL)
            .setSettings(AppSettingsPB.newBuilder().setNursingRecordOverwriteCreatedBy(true)
                .setScoreAllowEditRecordedBy(true).setJfkUseNativePrint(true)).build();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> failingService.updateAppSettings(ProtoUtils.protoToJson(request)));

        assertThat(failure).hasMessage("保存通用设置失败");
        assertThat(departmentSettingsCount()).isZero();
        for (int functionId : List.of(9, 10, 11)) {
            assertThat(lockCount(LockKeys.deptSystemSettings(DEPT_ID, functionId))).isZero();
        }
    }

    private void runContendingUpdates(
        String key, Supplier<GenericResp> first, Supplier<GenericResp> second
    ) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = pool.submit(() -> executor.execute(List.of(key), () -> {
                locked.countDown();
                try {
                    assertTrue(release.await(30, TimeUnit.SECONDS), "等待释放业务锁超时");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return null;
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS), "未取得业务锁");
            Future<GenericResp> firstResult = pool.submit(() -> authenticated(first));
            Future<GenericResp> secondResult = pool.submit(() -> authenticated(second));
            // 两个请求都停在业务锁处，释放前不会更新配置行。
            assertTrue(waitForTwoBlockedRequests(), "两个请求应同时等待配置业务锁");
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            assertOk(firstResult.get(15, TimeUnit.SECONDS));
            assertOk(secondResult.get(15, TimeUnit.SECONDS));
            assertThat(lockCount(key)).isEqualTo(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    private boolean waitForTwoBlockedRequests() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%app_transaction_locks%'
                """, Integer.class);
            if (waiting != null && waiting == 2) return true;
            Thread.sleep(50);
        }
        return false;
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

    private GenericResp updateApp(AppSettingsPB settings, AppSettingTypeEnum... types) {
        return service.updateAppSettings(ProtoUtils.protoToJson(UpdateAppSettingsReq.newBuilder()
            .setDeptId(DEPT_ID).setSettings(settings).addAllChangedType(List.of(types)).build()));
    }

    private void assertOk(GenericResp response) {
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private int lockCount(String key) {
        return jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM app_transaction_locks WHERE resource_key = ?",
            Integer.class, key);
    }

    private int departmentSettingsCount() {
        return jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM dept_system_settings WHERE dept_id = ?", Integer.class, DEPT_ID);
    }

    private void cleanDepartment() {
        jdbcTemplate.update("DELETE FROM dept_system_settings WHERE dept_id = ?", DEPT_ID);
        jdbcTemplate.update("DELETE FROM dragable_form_templates WHERE dept_id = ?", DEPT_ID);
        jdbcTemplate.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT_ID);
        jdbcTemplate.update("DELETE FROM rbac_accounts WHERE account_id = ?", ACCOUNT);
        jdbcTemplate.update("DELETE FROM app_transaction_locks WHERE resource_key LIKE ?",
            "dept_system_settings:" + DEPT_ID + ":%");
    }

    private static final String DEPT_ID = "setting-lock-tests";
    private static final String ACCOUNT = "setting-lock-tests-user";
    private static final int LOGO_FUNCTION_ID = SystemSettingFunctionId.GET_APP_LOGO_VALUE;
    private SystemSettings previousLogo;
    private boolean logoLockExisted;

    @Autowired private SettingService service;
    @Autowired private LockExecutor executor;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ProtoConfig protoConfig;
    @Autowired private ConfigurableApplicationContext context;
    @Autowired private UserQuery users;
    @Autowired private SettingsStore settingsStore;
    @Autowired private DeptSystemSettingsRepository deptSettingsRepo;
    @Autowired private SystemSettingsRepository systemSettingsRepo;
    @Autowired private DragableFormTemplateRepository templates;
}
