package com.jingyicare.jingyi_icis_engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

import com.google.protobuf.TextFormat;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationOrderLabelConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisPatient.PatientEnumsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisText.Text;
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

    private Config loadConfig(String path, Resource frequencyResource) {
        return new ProtoConfig(null, "", new ClassPathResource(path),
            null, null, null, null, null,
            new ClassPathResource("config/pbtxt/medication_config.pb.txt"), frequencyResource,
            StandardCharsets.UTF_8.name()).getConfig();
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
        assertThat(builder.getStatusCodeMsg(StatusCode.ACCOUNT_DEPARTMENT_DUPLICATE_VALUE))
            .isEqualTo("账号科室不能重复");
        assertThat(StatusCode.ACCOUNT_NOT_FOUND_VALUE).isEqualTo(3);
        assertThat(builder.getStatusCodeMsg(StatusCode.ACCOUNT_NOT_FOUND_VALUE))
            .isEqualTo("未找到当前用户信息");
        assertThat(builder.getStatusCodeMsg(StatusCode.PATIENT_SCORE_ID_NOT_MATCH_VALUE))
            .isEqualTo("患者或评分类型与原评分记录不一致");
        assertThat(builder.getStatusCodeMsg(StatusCode.SCORE_GROUP_SCORE_NOT_MATCH_VALUE))
            .isEqualTo("评分总分与评分明细不一致");
        assertThat(builder.getWebApiMessage().getYesStr()).isNotBlank();
        assertThat(builder.getEnumText().getBloodRhNegativeStrList()).containsExactly("RH阴性");
        assertThat(builder.getEnumText().getBloodRhPositiveStrList()).containsExactly("RH阳性");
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
            assertThat(builder.getMenu().getGroupCount()).isGreaterThan(0);
            assertThat(builder.getRoleCount()).isGreaterThan(0);
            if (path.equals("text_resources/test_user.pb.txt")) {
                assertThat(builder.getDepartmentCount()).isEqualTo(1);
                assertThat(builder.getDepartment(0).getDeptId()).isEqualTo("99999");
                assertThat(builder.getDepartment(0).getDeptName()).isEqualTo("信息科");
            }
        }
    }
}
