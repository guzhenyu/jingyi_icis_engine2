package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Admission;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Diagnosis;

/** 仅做字面包含筛选。命中来源和显示文本分开，隐藏诊断列时不向客户端传诊断原文。 */
record RegistryDiagnosis(String text, String direct, boolean suspectMatch) {
    static RegistryDiagnosis match(RegistryQuery query, Admission patient, RegistryWindow window) {
        Set<String> labels = new LinkedHashSet<>();
        String primary = patient.diagnosis().strip();
        if (!primary.isEmpty()) labels.add(primary);
        boolean narrative = matches(primary, query.keywords());
        boolean structured = false;
        boolean extra = matches(primary, query.suspectKeywords());
        for (Diagnosis row : patient.diagnoses()) {
            if (!window.contains(row.confirmedAt())) continue;
            if (!row.name().isBlank()) labels.add(row.name().strip());
            structured |= query.disease().equalsIgnoreCase(row.code())
                || matches(row.name(), query.keywords()) || matches(row.code(), query.keywords());
            extra |= matches(row.name(), query.suspectKeywords())
                || matches(row.code(), query.suspectKeywords());
        }
        String direct = structured ? "结构化诊断" : narrative ? "诊断文本" : "";
        return new RegistryDiagnosis(String.join("；", labels), direct, extra);
    }

    boolean eligible(RegistryQuery query) {
        return !direct.isEmpty()
            || query.suspect() && (query.suspectKeywords().isEmpty() || suspectMatch);
    }

    private static boolean matches(String value, List<String> terms) {
        if (terms.isEmpty() || value.isBlank()) return false;
        String text = RegistryQuery.normalize(value);
        return terms.stream().anyMatch(text::contains);
    }
}
