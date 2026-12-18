package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Getter;
import lombok.Setter;

/** 仅使用现场核对过的精确编码。空配置保留人工核对，不推断用药、呼吸支持或标本。 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "doctor.factors")
public class DoctorSourceSettings {
    private String bgaFio2Unit = "";
    private String bgaPo2Unit = "";
    private String bgaPco2Unit = "";
    private String bgaPfRatioUnit = "";
    private Set<String> respiratorySupportModes = Set.of();
    private Set<String> unsupportedModes = Set.of();
    private Set<String> dopamineCodes = Set.of();
    private Set<String> dobutamineCodes = Set.of();
    private Set<String> epinephrineCodes = Set.of();
    private Set<String> norepinephrineCodes = Set.of();
    private Set<Integer> centralVenousTubeTypeIds = Set.of();
    private Set<String> coreTemperatureSites = Set.of("肛温", "核心体温", "直肠温");
    private Set<String> arterialSamples = Set.of("动脉血", "动脉全血", "动脉血气");
}
