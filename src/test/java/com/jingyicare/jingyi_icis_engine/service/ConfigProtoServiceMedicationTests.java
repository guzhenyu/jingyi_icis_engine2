package com.jingyicare.jingyi_icis_engine.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.TextFormat;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationExecutionActionPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetConfigResp;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationOrderEnumsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class ConfigProtoServiceMedicationTests {
    @Test
    void usesConfiguredActionLabelsAndKeepsFixedIds() throws TextFormat.ParseException {
        GetConfigResp response = buildResponse("""
            text { status_code_msg: "OK" }
            medication {
                enums {
                    order_labels {
                        duration_long_term: "长期用药"
                        from_manual: "历史补录"
                        superseded: "已更替"
                        medication_execution_action_type_start_txt: "启用"
                        medication_execution_action_type_pause_txt: " "
                    }
                    medication_channel_intravenous { id: 1 name: "静脉" }
                }
            }
            """);

        MedicationOrderEnumsPB enums = response.getMedicationOrderEnums();
        assertThat(enums.getDurationsList()).extracting(EnumValue::getId).containsExactly(0, 1);
        assertThat(enums.getValiditiesList()).extracting(EnumValue::getId).containsExactly(0, 1, 2);
        assertThat(enums.getActionsList()).extracting(EnumValue::getId)
            .containsExactly(0, 1, 2, 3, 4, 5);
        assertThat(enums.getDurations(0).getName()).isEqualTo("长期用药");
        assertThat(enums.getActionsList()).extracting(EnumValue::getName)
            .containsExactly("启用", "暂停", "恢复", "调速", "快推", "完成");
        assertThat(enums.getFromManualLabel()).isEqualTo("历史补录");
        assertThat(enums.getSupersededLabel()).isEqualTo("已更替");
        assertThat(response.getMedicationEnums().getMedicationChannelIntravenous().getName())
            .isEqualTo("静脉");
    }

    @Test
    void usesNewLabelsAndEmitsRequiredZeroValuesInJson() throws TextFormat.ParseException {
        GetConfigResp response = buildResponse("""
            text { status_code_msg: "OK" }
            medication {
                enums {
                    order_labels {
                        from_manual: "护士补录"
                        medication_execution_action_type_start_txt: "新开始"
                    }
                    medication_type_antibiotics { id: 1 name: "抗生素" }
                    medication_channel_intravenous { id: 1 name: "静脉" }
                    dose_rate_unit: "mL/h"
                    solid_unit: "mg"
                }
            }
            """);

        JsonObject json = JsonParser.parseString(ProtoUtils.protoToJson(response))
            .getAsJsonObject();
        JsonObject enums = json.getAsJsonObject("medicationOrderEnums");
        JsonObject actionStart = enums.getAsJsonArray("actions").get(0).getAsJsonObject();
        assertThat(enums.getAsJsonArray("durations").get(0).getAsJsonObject().get("id").getAsInt())
            .isZero();
        assertThat(enums.getAsJsonArray("validities").get(0).getAsJsonObject().get("id").getAsInt())
            .isZero();
        assertThat(actionStart.get("id").getAsInt()).isZero();
        assertThat(actionStart.get("name").getAsString()).isEqualTo("新开始");
        assertThat(enums.get("fromManualLabel").getAsString()).isEqualTo("护士补录");
        assertThat(enums.get("supersededLabel").getAsString()).isEqualTo("被覆盖");

        JsonObject dictionary = json.getAsJsonObject("medicationEnums");
        assertThat(dictionary.keySet()).contains(
            "medicationTypeAntibiotics", "medicationChannelIntravenous",
            "doseRateUnit", "solidUnit");
        assertThat(dictionary.keySet()).doesNotContain(
            "orderDurationTypeLongTerm", "orderDurationTypeOneTime", "orderDurationTypeManualEntry",
            "medicationOrderValidityTypeValid", "medicationOrderValidityTypeStopped",
            "medicationOrderValidityTypeCanceled", "medicationOrderValidityTypeOverwritten",
            "medicationOrderValidityTypeDurationOneTime", "medicationOrderValidityTypeManualEntry",
            "medicationExecutionActionTypeStart", "medicationExecutionActionTypePause",
            "medicationExecutionActionTypeResume", "medicationExecutionActionTypeAdjustSpeed",
            "medicationExecutionActionTypeFastPush", "medicationExecutionActionTypeComplete",
            "oneTimeExecutionStopStrategyIgnore", "oneTimeExecutionStopStrategyDeleteAll",
            "oneTimeExecutionStopStrategyDeleteAfter", "orderLabels");

        MedicationExecutionActionPB start = MedicationExecutionActionPB.newBuilder()
            .setActionType(MedicationOrderEnums.ACTION_TYPE_START).build();
        JsonObject action = JsonParser.parseString(ProtoUtils.protoToJson(start)).getAsJsonObject();
        assertThat(action.get("actionType").getAsInt()).isZero();
    }

    private GetConfigResp buildResponse(String text) throws TextFormat.ParseException {
        Config.Builder builder = Config.newBuilder();
        TextFormat.getParser().merge(text, builder);
        Config config = builder.build();
        ProtoConfig protoConfig = mock(ProtoConfig.class);
        when(protoConfig.getConfig()).thenReturn(config);
        return new ConfigProtoService(config, null, new PatientEnums(protoConfig),
            new MonEnums(protoConfig)).getWebApiConfig();
    }
}
