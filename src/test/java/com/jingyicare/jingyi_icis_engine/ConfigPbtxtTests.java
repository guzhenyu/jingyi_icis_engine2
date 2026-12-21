package com.jingyicare.jingyi_icis_engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

import com.google.protobuf.TextFormat;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationOrderLabelConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.MedicalOrderTypeNamePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisPatient.PatientEnumsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.QcItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisText.Text;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuItem;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuPermissionPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.UserConfigPB;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;

class ConfigPbtxtTests {
    @Test
    void shouldParseAllPatientConfigsWithRenamedFields() throws Exception {
        for (String path : List.of(
            "config/pbtxt/icis_config.pb.txt",
            "config/pbtxt/hospitals/ah2_icis_config.pb.txt",
            "config/pbtxt/hospitals/xaxrmyy_icis_config.pb.txt",
            "config/pbtxt/hospitals/xnxrmyy_icis_config.pb.txt"
        )) {
            Config.Builder builder = Config.newBuilder();
            try (InputStream input = Objects.requireNonNull(
                getClass().getClassLoader().getResourceAsStream(path), path
            )) {
                TextFormat.getParser().merge(new InputStreamReader(input, StandardCharsets.UTF_8), builder);
            }

            assertThat(builder.getLis().getVoidedStatusList()).as(path).containsExactly("已作废");
            PatientEnumsPB patientEnums = builder.getPatient().getEnumsV2();
            assertThat(patientEnums.getDischargeTypeTransferName()).isEqualTo("转出");
            assertThat(patientEnums.getDischargeTypeDeadName()).isEqualTo("死亡");
            assertThat(patientEnums.getDischargeTypeExitHospitalName()).isEqualTo("出院");
            List<String> columnIds = builder.getPatient().getDefaultDisplayFieldSettingsList().stream()
                .flatMap(setting -> setting.getTableList().stream())
                .flatMap(table -> table.getRequiredColList().stream())
                .map(column -> column.getColumnId())
                .toList();
            assertThat(columnIds).contains("from_dept_name", "discharge_type", "to_dept_name");
            assertThat(columnIds).doesNotContain(
                "admission_source_dept_name", "discharged_type", "discharged_dept_name"
            );
        }
    }

    @Test
    void shouldLoadMedicationDefaultsBeforeFrequencyConfig() {
        Config config = loadConfig("config/pbtxt/icis_config.pb.txt",
            new ClassPathResource("config/pbtxt/frequency_specs.pb.txt"));

        MedicationConfigPB medication = config.getMedication();
        assertThat(medication.getOrderGroupSettings().getAllowOrderTypeList())
            .containsExactly("西药");
        assertThat(medication.getOrderGroupSettings().getDoseDecimalPlaces()).isZero();
        assertThat(medication.getOrderGroupSettings().getAdminRateDecimalPlaces()).isEqualTo(2);
        assertThat(medication.getFreqSpec().getSpecCount()).isPositive();
    }

    @Test
    void shouldKeepHospitalMedicationOrderTypesAndDosePrecision() {
        Config xiuning = loadConfig("config/pbtxt/hospitals/xnxrmyy_icis_config.pb.txt", null);
        assertThat(xiuning.getMedication().getOrderGroupSettings().getAllowOrderTypeList())
            .containsExactly("西药", "西成药");

        Config ah2 = loadConfig("config/pbtxt/hospitals/ah2_icis_config.pb.txt", null);
        assertThat(ah2.getMedication().getOrderGroupSettings().getDoseDecimalPlaces()).isEqualTo(1);
        assertThat(ah2.getMedication().getOrderGroupSettings().getAdminRateDecimalPlaces())
            .isEqualTo(2);
        assertThat(ah2.getMedication().getOrderGroupSettings().getAllowOrderTypeList())
            .containsExactly("0");
    }

    @Test
    void shouldReadMannitolExclusionFromXinAnMedicationOrderRuleDefaults() {
        Config config = loadConfig("config/pbtxt/hospitals/xaxrmyy_icis_config.pb.txt", null);

        assertThat(config.getMedication().getOrderGroupSettings()
            .getMedicationNamesExcludedFromBalanceInList()).containsExactly("甘露醇注射液");
    }

    @Test
    void shouldReadMedicationOrderLabels() {
        for (String path : List.of(
            "config/pbtxt/icis_config.pb.txt",
            "config/pbtxt/hospitals/ah2_icis_config.pb.txt",
            "config/pbtxt/hospitals/xaxrmyy_icis_config.pb.txt",
            "config/pbtxt/hospitals/xnxrmyy_icis_config.pb.txt",
            "text_resources/icis_config.pb.txt"
        )) {
            MedicationOrderLabelConfigPB labels = loadConfig(path, null)
                .getMedication().getEnums().getOrderLabels();
            boolean testConfig = path.equals("text_resources/icis_config.pb.txt");
            assertThat(labels.getDurationLongTerm()).as(path)
                .isEqualTo(testConfig ? "长期医嘱" : "长期");
            assertThat(labels.getDurationOneTime()).as(path)
                .isEqualTo(testConfig ? "临时医嘱" : "临时");
            assertThat(labels.getFromManual()).as(path)
                .isEqualTo(testConfig ? "补录医嘱" : "补录");
            assertThat(List.of(labels.getValidityNormal(), labels.getValidityStopped(),
                labels.getValidityCanceled(), labels.getSuperseded())).as(path)
                .containsExactly("正常", "已停止", "已取消", "被覆盖");
            assertThat(List.of(
                labels.getOneTimeExecutionStopStrategyIgnoreTxt(),
                labels.getOneTimeExecutionStopStrategyDeleteAllTxt(),
                labels.getOneTimeExecutionStopStrategyDeleteAfterTxt()
            )).as(path).containsExactly(
                "忽略停止时间", "删除所有停止的执行记录", "删除停止时间之后的执行记录");
            assertThat(List.of(
                labels.getMedicationExecutionActionTypeStartTxt(),
                labels.getMedicationExecutionActionTypePauseTxt(),
                labels.getMedicationExecutionActionTypeResumeTxt(),
                labels.getMedicationExecutionActionTypeAdjustSpeedTxt(),
                labels.getMedicationExecutionActionTypeFastPushTxt(),
                labels.getMedicationExecutionActionTypeCompleteTxt()
            )).as(path).containsExactly("开始", "暂停", "恢复", "调速", "快推", "完成");
            assertThat(List.of(
                labels.getAdministrationRouteGroupInfusionPumpTxt(),
                labels.getAdministrationRouteGroupIntravenousDripTxt(),
                labels.getAdministrationRouteGroupIntravenousPushTxt(),
                labels.getAdministrationRouteGroupEnteralTxt(),
                labels.getAdministrationRouteGroupOthersTxt()
            )).as(path).containsExactly("微泵", "点滴", "静推", "肠胃", "其他");
        }
    }

    @Test
    void loadsSharedNursingRulesForAllBundledConfigs() {
        NursingOrderConfigPB defaults =
            loadConfig("config/pbtxt/icis_config.pb.txt", null).getNursingOrder();
        assertThat(defaults.getAllowedOrderTypeList())
            .extracting(MedicalOrderTypeNamePB::getType).containsExactly("诊疗", "文本");
        assertThat(defaults.getAllowedOrderType(0).getNameList()).hasSize(17)
            .contains("腹内压监测", "吸痰护理");

        for (String path : List.of(
            "config/pbtxt/hospitals/xnxrmyy_icis_config.pb.txt",
            "config/pbtxt/hospitals/xaxrmyy_icis_config.pb.txt",
            "config/pbtxt/hospitals/ah2_icis_config.pb.txt",
            "text_resources/icis_config.pb.txt"
        )) {
            assertThat(loadConfig(path, null).getNursingOrder()).as(path).isEqualTo(defaults);
        }

        assertThat(loadConfig("config/pbtxt/hospitals/ah2_icis_config.pb.txt", null)
            .getNursingRecord().getDefaultDeptGroupList()).isNotEmpty();
    }

    @Test
    void loadsNursingDefaultsForExternalMainConfigAndPreservesExplicitRules(@TempDir Path tempDir)
        throws Exception
    {
        Resource bundled = new ClassPathResource("config/pbtxt/icis_config.pb.txt");
        Resource sharedRules = new ClassPathResource(NURSING_ORDER_CONFIG_PATH);
        NursingOrderConfigPB defaults =
            loadConfig(bundled, null, "", sharedRules).getNursingOrder();
        Path external = tempDir.resolve("main.pb.txt");
        Files.writeString(external, "zone_id: \"Asia/Shanghai\"\n");
        assertThat(loadConfig(bundled, null, external.toString(), sharedRules).getNursingOrder())
            .isEqualTo(defaults);
        assertThat(loadConfig(new FileSystemResource(external), null, "", sharedRules)
            .getNursingOrder()).isEqualTo(defaults);

        Resource rulesFile = new ByteArrayResource("""
            allowed_order_type { type: "诊疗" name: "医院自定义护理" }
            """.getBytes(StandardCharsets.UTF_8));
        NursingOrderConfigPB configured =
            loadConfig(bundled, null, external.toString(), rulesFile).getNursingOrder();
        assertThat(configured.getAllowedOrderTypeList()).containsExactly(
            MedicalOrderTypeNamePB.newBuilder()
                .setType("诊疗").addName("医院自定义护理").build());

        Files.writeString(external, """
            nursing_order {
                allowed_order_type { type: "文本" name: "主配置护理" }
            }
            """);
        assertThat(loadConfig(bundled, null, external.toString(), rulesFile).getNursingOrder()
            .getAllowedOrderTypeList()).containsExactly(
                MedicalOrderTypeNamePB.newBuilder()
                    .setType("文本").addName("主配置护理").build());

        Files.writeString(external, "nursing_order {}\n");
        Config empty = loadConfig(bundled, null, external.toString(), sharedRules);
        assertThat(empty.hasNursingOrder()).isTrue();
        assertThat(empty.getNursingOrder().getAllowedOrderTypeList()).isEmpty();

        assertThat(loadConfig(
            bundled, null, tempDir.resolve("missing.pb.txt").toString(), sharedRules
        ).getNursingOrder()).isEqualTo(defaults);
    }

    private Config loadConfig(String path, Resource frequencyResource) {
        return loadConfig(new ClassPathResource(path), frequencyResource, "",
            new ClassPathResource(NURSING_ORDER_CONFIG_PATH));
    }

    private Config loadConfig(
        Resource primary, Resource frequencyResource, String externalPath,
        Resource nursingOrderResource
    ) {
        return new ProtoConfig(null, externalPath, primary,
            null, null, null, null, null,
            new ClassPathResource("config/pbtxt/medication_config.pb.txt"),
            nursingOrderResource, new ClassPathResource("config/pbtxt/doctor_score.pb.txt"),
            frequencyResource, StandardCharsets.UTF_8.name()).getConfig();
    }

    @Test
    void shouldParseCommonTextConfig() throws Exception {
        Text.Builder builder = Text.newBuilder();
        try (InputStream input = Objects.requireNonNull(
            getClass().getClassLoader().getResourceAsStream("config/pbtxt/common_text.pb.txt"),
            "config/pbtxt/common_text.pb.txt"
        )) {
            TextFormat.getParser().merge(new InputStreamReader(input, StandardCharsets.UTF_8), builder);
        }

        assertThat(builder.getStatusCodeMsgList()).contains("ok", "患者不存在");
        assertThat(builder.getStatusCodeMsgCount()).isEqualTo(StatusCode.LAST_CODE_VALUE);
        assertThat(builder.getStatusCodeMsg(StatusCode.LIS_VOIDED_STATUS_CHANGED_VALUE))
            .contains("重新加载");
        assertThat(builder.getStatusCodeMsg(StatusCode.LIS_VOIDED_STATUS_INVALID_VALUE))
            .contains("报告作废状态配置异常");
        assertThat(builder.getStatusCodeMsg(StatusCode.BGA_WRITE_VERSION_MISMATCH_VALUE))
            .contains("血气记录", "操作未生效", "刷新");
        assertThat(builder.getStatusCodeMsg(StatusCode.DRAINAGE_TUBE_TYPE_IN_USE_VALUE))
            .contains("引流分类", "停用");
        assertThat(builder.getStatusCodeMsg(StatusCode.ACCOUNT_DEPARTMENT_DUPLICATE_VALUE))
            .isEqualTo("账号科室不能重复");
        assertThat(StatusCode.ACCOUNT_NOT_FOUND_VALUE).isEqualTo(3);
        assertThat(builder.getStatusCodeMsg(StatusCode.ACCOUNT_NOT_FOUND_VALUE))
            .isEqualTo("未找到当前用户信息");
        assertThat(builder.getStatusCodeMsg(StatusCode.PATIENT_SCORE_ID_NOT_MATCH_VALUE))
            .isEqualTo("患者或评分类型与原评分记录不一致");
        assertThat(builder.getStatusCodeMsg(StatusCode.SCORE_GROUP_SCORE_NOT_MATCH_VALUE))
            .isEqualTo("评分总分与评分明细不一致");
        assertThat(builder.getStatusCodeMsg(StatusCode.NURSING_ORDER_FREQUENCY_IN_USE_VALUE))
            .contains("护嘱引用");
        assertThat(builder.getStatusCodeMsg(
            StatusCode.NURSING_ORDER_TEMPLATE_FREQUENCY_IN_USE_VALUE
        )).contains("护嘱模板引用");
        assertThat(builder.getWebApiMessage().getYesStr()).isNotBlank();
        assertThat(builder.getEnumText().getBloodRhNegativeStrList()).containsExactly("RH阴性");
        assertThat(builder.getEnumText().getBloodRhPositiveStrList()).containsExactly("RH阳性");
    }

    @Test
    void qualityControlDefaultsHaveUniqueCodesAndDescribeLocalTrials() throws Exception {
        IcuQcConfigPB.Builder config = IcuQcConfigPB.newBuilder();
        Resource file = new ClassPathResource("config/pbtxt/icis_qc_config.pb.txt");
        try (InputStream input = file.getInputStream()) {
            TextFormat.getParser().merge(new InputStreamReader(input, StandardCharsets.UTF_8),
                config);
        }
        assertThat(config.getItemList()).hasSize(19)
            .extracting(QcItemPB::getCode).doesNotHaveDuplicates();
        assertThat(config.getItemList()).allSatisfy(item -> {
            assertThat(item.getName()).isNotBlank();
            assertThat(item.getCalcFormula()).isNotBlank();
        });
        assertThat(config.getItem(12).getCalcFormula()).contains("计划拔管");
        assertThat(config.getItem(15).getCalcFormula()).contains("首次确诊候选");
        assertThat(config.getItem(16).getCalcFormula()).contains("首次确诊候选");
        assertThat(config.getItem(18).getCalcFormula()).contains("开嘱率", "启动率");
    }

    @Test
    void shouldParseExtractedUserConfigs() throws Exception {
        for (String path : new String[] {
            "config/pbtxt/common_user.pb.txt",
            "text_resources/test_user.pb.txt",
        }) {
            UserConfigPB.Builder builder = UserConfigPB.newBuilder();
            try (InputStream input = Objects.requireNonNull(
                getClass().getClassLoader().getResourceAsStream(path), path
            )) {
                TextFormat.getParser().merge(new InputStreamReader(input, StandardCharsets.UTF_8), builder);
            }

            assertThat(builder.getAdminAccountId()).isEqualTo("admin");
            List<MenuItem> settings = builder.getMenu().getGroupList().stream()
                .filter(group -> group.getGroupId() == 16).findFirst().orElseThrow()
                .getItemsList();
            assertThat(settings).as(path).extracting(MenuItem::getFunctionId)
                .startsWith(29, 53, 52, 54, 30).endsWith(46, 55)
                .doesNotContain(45).doesNotHaveDuplicates();
            assertThat(settings).as(path).extracting(MenuItem::getName)
                .startsWith("基础功能配置", "观察记录配置", "医嘱配置", "检验与血气配置", "字典配置")
                .endsWith("菜单配置", "质控配置");
            assertThat(builder.getMenuPermissionList()).as(path)
                .filteredOn(permission -> permission.getMenuGroupId() == 16)
                .extracting(MenuPermissionPB::getPermissionId).containsExactly(6);
            assertThat(builder.getRoleCount()).isGreaterThan(0);
            if (path.equals("text_resources/test_user.pb.txt")) {
                assertThat(builder.getDepartmentCount()).isEqualTo(1);
                assertThat(builder.getDepartment(0).getDeptId()).isEqualTo("99999");
                assertThat(builder.getDepartment(0).getDeptName()).isEqualTo("信息科");
            }
        }
    }

    private static final String NURSING_ORDER_CONFIG_PATH =
        "config/pbtxt/nursing_order_config.pb.txt";
}
