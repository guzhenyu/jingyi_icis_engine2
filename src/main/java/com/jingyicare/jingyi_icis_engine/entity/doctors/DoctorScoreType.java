package com.jingyicare.jingyi_icis_engine.entity.doctors;

/** 接口、科室菜单与统一表共用稳定类型码。规则版本与类型分开，历史评分保留原版本。 */
public enum DoctorScoreType {
    APACHE("ApacheII", "ApacheII"),
    SOFA("Sofa", "SofaClassic"),
    CAPRINI("Caprini", "CapriniLegacy"),
    PADUA("Padua", "Padua"),
    CAPRINI_2013("Caprini2013", "Caprini2013");

    DoctorScoreType(String code, String version) {
        this.code = code;
        this.version = version;
    }

    public static DoctorScoreType fromCode(String code) {
        for (DoctorScoreType type : values()) {
            if (type.code.equals(code)) return type;
        }
        throw new IllegalArgumentException("未知医生评分类型");
    }

    public String code() { return code; }
    public String ruleVersion() { return version; }

    private final String code;
    private final String version;
}
