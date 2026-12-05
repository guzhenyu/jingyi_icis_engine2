package com.jingyicare.jingyi_icis_engine.service.orders.medication;

import static com.jingyicare.jingyi_icis_engine.utils.StrUtils.getStringOrDefault;

import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MEnums;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationOrderEnumsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationOrderLabelConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;

public final class MedicationOrderEnums {
    private MedicationOrderEnums() {}

    public static int normalizeDurationType(Integer durationType) {
        return Objects.equals(durationType, DURATION_LONG_TERM) ? DURATION_LONG_TERM
            : DURATION_ONE_TIME;
    }

    public static int normalizeValidity(Integer orderValidity) {
        if (Objects.equals(orderValidity, VALIDITY_NORMAL)
            || Objects.equals(orderValidity, VALIDITY_STOPPED)) {
            return orderValidity;
        }
        return VALIDITY_CANCELED;
    }

    public static boolean isActionType(Integer actionType) {
        return actionType != null && actionType >= ACTION_TYPE_START
            && actionType <= ACTION_TYPE_COMPLETE;
    }

    public static MedicationOrderEnumsPB toMedicationOrderEnumsPB(MEnums config) {
        MedicationOrderLabelConfigPB labels = config.getOrderLabels();
        return MedicationOrderEnumsPB.newBuilder()
            .addDurations(value(DURATION_LONG_TERM, labels.getDurationLongTerm(),
                config.getOrderDurationTypeLongTerm(), "长期"))
            .addDurations(value(DURATION_ONE_TIME, labels.getDurationOneTime(),
                config.getOrderDurationTypeOneTime(), "临时"))
            .addValidities(value(VALIDITY_NORMAL, labels.getValidityNormal(),
                config.getMedicationOrderValidityTypeValid(), "正常"))
            .addValidities(value(VALIDITY_STOPPED, labels.getValidityStopped(),
                config.getMedicationOrderValidityTypeStopped(), "已停止"))
            .addValidities(value(VALIDITY_CANCELED, labels.getValidityCanceled(),
                config.getMedicationOrderValidityTypeCanceled(), "已取消"))
            .addActions(value(ACTION_TYPE_START, labels.getActionStart(),
                config.getMedicationExecutionActionTypeStart(), "开始"))
            .addActions(value(ACTION_TYPE_PAUSE, labels.getActionPause(),
                config.getMedicationExecutionActionTypePause(), "暂停"))
            .addActions(value(ACTION_TYPE_RESUME, labels.getActionResume(),
                config.getMedicationExecutionActionTypeResume(), "恢复"))
            .addActions(value(ACTION_TYPE_ADJUST_SPEED, labels.getActionAdjustSpeed(),
                config.getMedicationExecutionActionTypeAdjustSpeed(), "调速"))
            .addActions(value(ACTION_TYPE_FAST_PUSH, labels.getActionFastPush(),
                config.getMedicationExecutionActionTypeFastPush(), "快推"))
            .addActions(value(ACTION_TYPE_COMPLETE, labels.getActionComplete(),
                config.getMedicationExecutionActionTypeComplete(), "完成"))
            .setFromManualLabel(label(labels.getFromManual(),
                config.getOrderDurationTypeManualEntry(),
                getStringOrDefault(config.getMedicationOrderValidityTypeManualEntry().getName(),
                    "补录")))
            .setSupersededLabel(label(labels.getSuperseded(),
                config.getMedicationOrderValidityTypeOverwritten(), "被覆盖"))
            .build();
    }

    public static MEnums.Builder toLegacyMEnumsBuilder(
        MEnums config, MedicationOrderEnumsPB enums
    ) {
        // 过渡期继续为旧页面提供同名字段，历史编号只在这里用于组装响应。
        return config.toBuilder().clearOrderLabels()
            .setOrderDurationTypeLongTerm(enums.getDurations(DURATION_LONG_TERM))
            .setOrderDurationTypeOneTime(enums.getDurations(DURATION_ONE_TIME))
            .setOrderDurationTypeManualEntry(
                value(LEGACY_DURATION_MANUAL, enums.getFromManualLabel()))
            .setMedicationOrderValidityTypeValid(enums.getValidities(VALIDITY_NORMAL))
            .setMedicationOrderValidityTypeStopped(enums.getValidities(VALIDITY_STOPPED))
            .setMedicationOrderValidityTypeCanceled(enums.getValidities(VALIDITY_CANCELED))
            .setMedicationOrderValidityTypeOverwritten(
                value(LEGACY_VALIDITY_SUPERSEDED, enums.getSupersededLabel()))
            .setMedicationOrderValidityTypeDurationOneTime(value(LEGACY_VALIDITY_ONE_TIME,
                getStringOrDefault(config.getMedicationOrderValidityTypeDurationOneTime().getName(),
                    "临时医嘱")))
            .setMedicationOrderValidityTypeManualEntry(value(LEGACY_VALIDITY_MANUAL,
                config.getOrderLabels().getFromManual(),
                config.getMedicationOrderValidityTypeManualEntry(), "补录医嘱"))
            .setMedicationExecutionActionTypeStart(enums.getActions(ACTION_TYPE_START))
            .setMedicationExecutionActionTypePause(enums.getActions(ACTION_TYPE_PAUSE))
            .setMedicationExecutionActionTypeResume(enums.getActions(ACTION_TYPE_RESUME))
            .setMedicationExecutionActionTypeAdjustSpeed(enums.getActions(ACTION_TYPE_ADJUST_SPEED))
            .setMedicationExecutionActionTypeFastPush(enums.getActions(ACTION_TYPE_FAST_PUSH))
            .setMedicationExecutionActionTypeComplete(enums.getActions(ACTION_TYPE_COMPLETE));
    }

    private static EnumValue value(int id, String name) {
        return EnumValue.newBuilder().setId(id).setName(name).build();
    }

    private static EnumValue value(int id, String name, EnumValue legacy, String defaultLabel) {
        return value(id, label(name, legacy, defaultLabel));
    }

    private static String label(String name, EnumValue legacy, String defaultLabel) {
        return getStringOrDefault(name, getStringOrDefault(legacy.getName(), defaultLabel));
    }

    public static final int DURATION_LONG_TERM = 0;
    public static final int DURATION_ONE_TIME = 1;

    public static final int VALIDITY_NORMAL = 0;
    public static final int VALIDITY_STOPPED = 1;
    public static final int VALIDITY_CANCELED = 2;

    public static final int ACTION_TYPE_START = 0;
    public static final int ACTION_TYPE_PAUSE = 1;
    public static final int ACTION_TYPE_RESUME = 2;
    public static final int ACTION_TYPE_ADJUST_SPEED = 3;
    public static final int ACTION_TYPE_FAST_PUSH = 4;
    public static final int ACTION_TYPE_COMPLETE = 5;

    private static final int LEGACY_DURATION_MANUAL = 2;
    private static final int LEGACY_VALIDITY_SUPERSEDED = 3;
    private static final int LEGACY_VALIDITY_ONE_TIME = 4;
    private static final int LEGACY_VALIDITY_MANUAL = 5;
}
