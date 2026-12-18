package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;

/** 专病库实验的固定编码。名称与单位取科室字典，血压按实际测量方式分别输出。 */
public final class RegistryEnums {
    private RegistryEnums() {}

    public record Feature(String code, String label, String unit) {
        Feature configured(MonitoringParamPB param) {
            if (param == null) return this;
            String name = param.getName();
            String configuredUnit = param.getValueMeta().getUnit();
            return new Feature(code, name.isBlank() ? label : name,
                configuredUnit.isBlank() ? unit : configuredUnit);
        }
    }

    public record Disease(
        String id, String label, List<String> keywords, List<String> suspectKeywords
    ) {}

    public static final List<Feature> FEATURES = List.of(
        new Feature("hr", "心率", "bpm"),
        new Feature("respiratory_rate", "呼吸频率", "bpm"),
        new Feature("temperature", "体温", "℃"),
        new Feature("Spo2", "血氧饱和度", "%"),
        new Feature("ibp_m", "有创平均压", "mmHg"),
        new Feature("nibp_m", "无创平均压", "mmHg"),
        new Feature("ibp_s", "有创收缩压", "mmHg"),
        new Feature("nibp_s", "无创收缩压", "mmHg"),
        new Feature("urine_output", "尿量", "ml"),
        new Feature("vent_fio2", "吸氧浓度", "%")
    );

    static final Set<String> CODES = FEATURES.stream().map(Feature::code)
        .collect(Collectors.toUnmodifiableSet());
    public static final List<String> COLUMNS = List.of("name", "gender", "age", "mrn", "diagnosis",
        "admissionTime", "sofaTime", "sofa");
    public static final List<Disease> DISEASES = List.of(
        new Disease("SEPSIS", "脓毒症",
            List.of("脓毒症", "脓毒血症", "感染性休克", "脓毒性休克", "Sepsis"),
            List.of("感染", "肺炎", "腹膜炎", "肾盂肾炎", "菌血症")),
        new Disease("ARDS", "急性呼吸窘迫",
            List.of("急性呼吸窘迫", "ARDS"), List.of("呼吸衰竭", "低氧血症")),
        new Disease("RENAL_INFECTION", "急性肾感染",
            List.of("急性肾感染", "急性肾盂肾炎"), List.of("尿路感染", "泌尿系感染")),
        new Disease("SEVERE_PNEUMONIA", "重症肺炎",
            List.of("重症肺炎", "重症社区获得性肺炎", "重症医院获得性肺炎"),
            List.of("肺炎", "肺部感染"))
    );
}
