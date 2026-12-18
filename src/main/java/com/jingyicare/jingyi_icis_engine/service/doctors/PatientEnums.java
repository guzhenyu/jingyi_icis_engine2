package com.jingyicare.jingyi_icis_engine.service.doctors;

import java.util.Set;

/** 医生取数使用的院内标准键。LIS 外码、药品、项目及管型随部署变化，在运行时解析。 */
public final class PatientEnums {
    private PatientEnums() {}

    public static final class Monitoring {
        private Monitoring() {}
        public static final String TEMPERATURE = "temperature";
        public static final String RECTAL_TEMPERATURE = "rectal_temperature";
        public static final String TEMPERATURE_SOURCE = "temperature_source";
        public static final String HR = "hr";
        public static final String RESPIRATORY_RATE = "respiratory_rate";
        public static final String IBP_M = "ibp_m";
        public static final String NIBP_M = "nibp_m";
        public static final String IBP_S = "ibp_s";
        public static final String NIBP_S = "nibp_s";
        public static final String IBP_D = "ibp_d";
        public static final String NIBP_D = "nibp_d";
        public static final String SPO2 = "Spo2";
        public static final String URINE_OUTPUT = "urine_output";
        public static final String VENT_MODE = "vent_respiratory_mode";
        public static final String VENT_FIO2 = "vent_fio2";
        public static final String VENT_FIO2_SET = "vent_fio2_set";
        public static final Set<String> ALL = Set.of(TEMPERATURE, RECTAL_TEMPERATURE,
            TEMPERATURE_SOURCE, HR, RESPIRATORY_RATE, IBP_M, NIBP_M, IBP_S, NIBP_S, IBP_D,
            NIBP_D, SPO2, URINE_OUTPUT, VENT_MODE, VENT_FIO2, VENT_FIO2_SET);
    }

    public static final class NursingScore {
        private NursingScore() {}
        public static final String GCS = "gcs";
    }

    public static final class Lis {
        private Lis() {}
        public static final String NA = "lis_Na+";
        public static final String K = "lis_K+";
        public static final String CREA = "lis_CREA";
        public static final String HCT = "lis_HCT";
        public static final String WBC = "lis_WBC";
        public static final String PLT = "lis_PLT";
        public static final String TBIL = "lis_TBIL";
        public static final String FIO2 = "lis_FiO2";
        public static final String PAO2 = "lis_PaO2";
        public static final String AADO2 = "lis_AaDO2";
        public static final String PH = "lis_PH";
        public static final String HCO3 = "lis_HCO₃⁻";
        public static final String INR = "lis_PT/INR";
        public static final Set<String> ALL = Set.of(NA, K, CREA, HCT, WBC, PLT, TBIL,
            FIO2, PAO2, AADO2, PH, HCO3, INR);
    }

    public static final class Bga {
        private Bga() {}
        public static final int ARTERIAL = 1;
        public static final String PO2 = "bga_po2"; // bga_pao2 为肺泡氧分压
        public static final String PCO2 = "bga_pco2";
        public static final String FIO2 = "bga_fio2";
        public static final String AADO2 = "bga_aado2";
        public static final String PH = "bga_ph";
        public static final String PF_RATIO = "bga_pao2/fio2";
        public static final String NA = "bga_na+";
        public static final String K = "bga_k+";
        public static final Set<String> ALL = Set.of(PO2, PCO2, FIO2, AADO2, PH, PF_RATIO, NA, K);
    }
}
