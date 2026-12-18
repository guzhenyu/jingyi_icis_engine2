package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.Reading;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;

/** 只在医生取数时合并报告的不同批准版本。跨日补集和报告正文共享去重范围。 */
record DoctorLisReports(List<PatientLisItemPB> eligible, Map<String, PatientLisItemPB> headers,
                        Map<String, Set<String>> rejected, Map<String, ArterialPanel> panels) {
    static DoctorLisReports collect(
        FactorSession s, List<PatientSnapshotPB> days, String hisPid, Map<String, String> keys,
        Map<String, List<String>> mappings, String arterialItem, Set<String> otherGasItems,
        DoctorSourceSettings settings, Set<String> voided
    ) {
        Set<String> requested = new HashSet<>();
        for (String code : keys.keySet()) requested.addAll(mappings.getOrDefault(code, List.of()));
        Set<String> imports = ArterialPanel.importedItems(s, days);
        Map<String, Report> byReport = new LinkedHashMap<>();
        Map<String, Set<String>> rejected = new HashMap<>();
        Map<String, ArterialPanel> panels = new LinkedHashMap<>();
        Set<Long> seen = new HashSet<>();
        for (PatientSnapshotPB day : days) {
            for (List<PatientLisItemPB> items : List.of(day.getLisItemsList(),
                    day.getLisCollectionSupplementsList())) {
                for (PatientLisItemPB header : items) {
                    if (!hisPid.equals(header.getHisPid())) continue;
                    String id = header.getReportId();
                    Report report = byReport.computeIfAbsent(id, key -> new Report(header));
                    String item = BgaMetaMapper.normalizeCode(header.getLisItemCode());
                    if (item != null && imports.contains(item)) {
                        ArterialPanel origin = panels.computeIfAbsent(id, key ->
                            new ArterialPanel(id, false, item.equals(arterialItem), item,
                                LisMapper.reportTime(header)));
                        String sample = header.getSampleName().strip();
                        origin.invalidSample |= otherGasItems.contains(item)
                            || !(settings.getArterialSamples().contains(sample)
                                || sample.isBlank() && origin.mapped);
                        origin.voided |= voided.contains(header.getStatus());
                    }
                    for (PatientLisResultPB result : header.getResultsList()) {
                        if (!panels.containsKey(id)
                            && !requested.contains(result.getExternalParamCode())) continue;
                        if (seen.add(result.getId())) {
                            report.include(s.window, result, rejected, voided.contains(header.getStatus()));
                        }
                    }
                }
            }
        }
        List<PatientLisItemPB> eligible = new ArrayList<>();
        Map<String, PatientLisItemPB> headers = new HashMap<>();
        byReport.forEach((id, report) -> {
            PatientLisItemPB selected = report.select(s.window, panels.get(id), keys, mappings);
            if (selected.getResultsCount() > 0) {
                headers.put(id, report.header);
                eligible.add(selected);
            }
        });
        return new DoctorLisReports(eligible, headers, rejected, panels);
    }

    // 按科室血气外码核对同份报告已批准的最新版本，仅用于校验已保存血气。
    void checkImportedGas(FactorSession s, Map<String, List<String>> mapping) {
        for (PatientLisItemPB report : eligible) {
            ArterialPanel origin = panels.get(report.getReportId());
            if (origin == null || origin.invalidSample) continue;
            if (ApacheGradient.requested(s)) {
                origin.gradient = ApacheGradient.fromLis(report, mapping);
            }
            if (!s.any(ArterialGasFactors.ELECTROLYTES)) continue;
            for (PatientLisResultPB result : report.getResultsList()) {
                String external = result.getExternalParamCode();
                List<String> targets = mapping.getOrDefault(external, List.of());
                if (targets.size() != 1) continue;
                String code = ArterialGasFactors.KEYS.get(targets.getFirst());
                if (code == null || !ArterialGasFactors.ELECTROLYTES.contains(code)
                    || !s.needs(code)) continue;
                Double raw = FactorUnits.number(result.getResultStr());
                Double value = raw == null ? null
                    : FactorUnits.convert(code, raw, result.getUnit());
                if (value == null) {
                    origin.unverified.add(code);
                    continue;
                }
                LocalDateTime time = LisMapper.collectionTime(report, result);
                origin.put(new Reading(code, value, time, result.getId(),
                    FactorSession.evidence(code, "LIS", result.getId(), external,
                        result.getResultStr(), result.getUnit(), time,
                        LisMapper.resultTime(report, result))), s);
            }
        }
    }

    private static final class Report {
        Report(PatientLisItemPB header) {
            this.header = header;
        }

        void include(EvaluationWindow window, PatientLisResultPB result,
                     Map<String, Set<String>> rejected, boolean voided) {
            LocalDateTime time = LisMapper.collectionTime(header, result);
            LocalDateTime approval = LisMapper.resultTime(header, result);
            String external = result.getExternalParamCode();
            if (voided || approval == null || approval.isAfter(window.previewAt())) {
                if (window.contains(time)) {
                    pending.add(external);
                    rejected.computeIfAbsent(external, k -> new TreeSet<>())
                        .add(voided ? "报告已作废" : "预览时尚未批准");
                }
                return;
            }
            latest.merge(external, new Approved(result, time, approval), Approved::latest);
        }

        // 先合并、再判断窗口。无效的最新版本不能使更正前的旧值重新参与评分。
        PatientLisItemPB select(EvaluationWindow window, ArterialPanel origin,
                                Map<String, String> keys, Map<String, List<String>> mappings) {
            PatientLisItemPB.Builder selected = header.toBuilder().clearResults();
            for (Approved entry : latest.values()) {
                if (origin != null) origin.observe(window, entry.time(), entry.approval());
                if (window.contains(entry.time())) selected.addResults(entry.result());
            }
            if (origin != null && !pending.isEmpty()) {
                // 同一报告只批准了一部分时，其他参数不能借已批准参数的时间参与取值。
                origin.hasPending = true;
                pending.removeAll(latest.keySet());
                keys.forEach((standard, code) -> {
                    if (ArterialGasFactors.ELECTROLYTES.contains(code)) return;
                    if (mappings.getOrDefault(standard, List.of()).stream().anyMatch(pending::contains)) {
                        origin.unverified.add(code);
                    }
                });
            }
            return selected.build();
        }

        private final PatientLisItemPB header;
        private final Map<String, Approved> latest = new LinkedHashMap<>();
        private final Set<String> pending = new HashSet<>();
    }

    private record Approved(PatientLisResultPB result, LocalDateTime time, LocalDateTime approval) {
        static Approved latest(Approved left, Approved right) {
            int order = left.approval.compareTo(right.approval);
            if (order == 0) order = Long.compare(left.result.getId(), right.result.getId());
            return order >= 0 ? left : right;
        }
    }
}
