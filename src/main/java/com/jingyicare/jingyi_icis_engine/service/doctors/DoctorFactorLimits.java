package com.jingyicare.jingyi_icis_engine.service.doctors;

/** 自动候选和手工评分共用同一取值范围。传入值已换算成量表的单位。 */
public final class DoctorFactorLimits {
    private DoctorFactorLimits() {}

    public static boolean isValid(String code, double value) {
        return Double.isFinite(value) && switch (code) {
            case "age" -> value >= 0 && value <= 150 && value == Math.rint(value);
            case "glasgow_coma_scale" -> value >= 3 && value <= 15 && value == Math.rint(value);
            case "fio2" -> value >= 21 && value <= 100;
            case "ph" -> value > 0 && value <= 14;
            case "hematocrit", "oxygen_saturation" -> value >= 0 && value <= 100;
            case "body_temperature" -> value > 0 && value < 100;
            default -> value >= 0;
        };
    }
}
