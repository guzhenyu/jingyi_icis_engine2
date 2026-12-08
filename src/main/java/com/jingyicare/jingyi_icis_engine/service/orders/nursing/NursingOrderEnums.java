package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

public final class NursingOrderEnums {
    private NursingOrderEnums() {}

    public static boolean isHisSynced(NursingOrder order) {
        return order != null && SOURCE_MEDICAL_ORDERS.equals(order.getSource())
            && !StrUtils.isBlank(order.getMedicalOrderId());
    }

    // 护嘱历史编码与 HIS 医嘱的时长编码不同。
    public static final int DURATION_ONE_TIME = 0;
    public static final int DURATION_LONG_TERM = 1;
    public static final String SOURCE_MEDICAL_ORDERS = "medical_orders";
    public static final int HIS_ORDER_TEMPLATE_ID = 0;
    public static final String HIS_ORDER_GROUP_NAME = "His护嘱";
}
