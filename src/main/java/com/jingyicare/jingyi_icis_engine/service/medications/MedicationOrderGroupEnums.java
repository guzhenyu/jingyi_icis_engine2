package com.jingyicare.jingyi_icis_engine.service.medications;

import java.util.Objects;

public final class MedicationOrderGroupEnums {
    private MedicationOrderGroupEnums() {}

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

    public static final int DURATION_LONG_TERM = 0;
    public static final int DURATION_ONE_TIME = 1;

    public static final int VALIDITY_NORMAL = 0;
    public static final int VALIDITY_STOPPED = 1;
    public static final int VALIDITY_CANCELED = 2;
}
