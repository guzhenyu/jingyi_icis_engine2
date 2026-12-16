package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.util.*;

import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMetaReader;

/** 按标本分组核对外码。一个标准项可用于多个评分，不能由同一结果认定两个不同指标。 */
final class DoctorLisMappings {
    DoctorLisMappings(Set<String> requested, LisMetaReader reader) {
        // 即使其中一项已手填，也要知道它是否和待补项共用外码。仅扩大配置核对范围，
        // 不扩大报告取数范围。常规检验与动脉血气的标本筛选互斥，可独立使用相同外码。
        Set<String> codes = new TreeSet<>(requested);
        if (!Collections.disjoint(requested, ROUTINE)) codes.addAll(ROUTINE);
        if (!Collections.disjoint(requested, ARTERIAL)) codes.addAll(ARTERIAL);
        byStandard = reader.mappings(codes);
        Map<External, Set<String>> targets = new HashMap<>();
        for (String standard : codes) {
            for (String code : byStandard.getOrDefault(standard, List.of())) {
                External external = new External(ARTERIAL.contains(standard), code);
                targets.computeIfAbsent(external, ignored -> new TreeSet<>()).add(standard);
            }
        }
        targets.forEach((external, standards) -> {
            if (standards.size() > 1) {
                conflicts.put(external, "外码 " + external.code() + " 同时对应多个指标 "
                    + String.join("、", standards) + "，请核对检验映射");
            }
        });
    }

    String conflict(String standard, String external) {
        return conflicts.get(new External(ARTERIAL.contains(standard), external));
    }

    private record External(boolean arterial, String code) {}

    static final Set<String> ROUTINE = Set.of(Lis.NA, Lis.K, Lis.CREA, Lis.HCT,
        Lis.WBC, Lis.PLT, Lis.TBIL, Lis.HCO3, Lis.INR);
    static final Set<String> ARTERIAL = Set.of(Lis.PH, Lis.PAO2, Lis.FIO2, Lis.AADO2);
    final Map<String, List<String>> byStandard;
    private final Map<External, String> conflicts = new HashMap<>();
}
