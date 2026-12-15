package com.jingyicare.jingyi_icis_engine.service.lis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.LisTimeValuePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.OverviewLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.OverviewLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.service.lis.LisResultFormatter.Reading;

final class LisOverviewAssembler {
    private LisOverviewAssembler() {}

    /** 医生按项目名汇总，每个指标独立选择最新结果，不能借用其他指标的时间。 */
    static List<OverviewLisItemPB> forDoctor(
        List<PatientLisItemPB> reports, LisResultFormatter formatter
    ) {
        Map<String, List<PatientLisItemPB>> groups = new TreeMap<>();
        for (PatientLisItemPB report : reports) {
            groups.computeIfAbsent(report.getLisItemName(), k -> new ArrayList<>()).add(report);
        }
        List<OverviewLisItemPB> items = new ArrayList<>();
        for (List<PatientLisItemPB> group : groups.values()) {
            Map<String, List<Reading>> byCode = new HashMap<>();
            for (PatientLisItemPB report : group) {
                for (PatientLisResultPB result : report.getResultsList()) {
                    byCode.computeIfAbsent(result.getExternalParamCode(), k -> new ArrayList<>())
                        .add(Reading.of(report, result));
                }
            }
            PatientLisItemPB latest = group.stream().max(
                Comparator.comparing(LisMapper::reportTime)).orElseThrow();
            List<OverviewLisResultPB> results = byCode.values().stream()
                .map(readings -> latestWithTrend(readings, formatter))
                .sorted(formatter.displayOrder()).toList();
            items.add(formatter.item(latest).addAllResult(results).build());
        }
        return items;
    }

    private static OverviewLisResultPB latestWithTrend(
        List<Reading> readings, LisResultFormatter formatter
    ) {
        readings.sort(Comparator.comparing(Reading::time)
            .thenComparingLong(r -> r.result().getId()).reversed());
        Reading latest = readings.getFirst();
        OverviewLisResultPB.Builder result = formatter.result(latest);
        for (Reading reading : readings) {
            LisTimeValuePB point = formatter.trendPoint(reading, latest.result().getUnit());
            // 最新为文本等不可比结果时，不能让历史曲线暗示当前仍为数值。
            if (point == null && reading == latest) break;
            if (point != null) result.addHisResult(point);
            if (result.getHisResultCount() == 3) break;
        }
        return result.build();
    }

    /** 护理逐单返回全部明细，包括同一指标的多条结果。 */
    static List<OverviewLisItemPB> forNursing(
        List<PatientLisItemPB> reports, LisResultFormatter formatter
    ) {
        return reports.stream().sorted(Comparator.comparing(LisMapper::reportTime)
            .reversed().thenComparing(PatientLisItemPB::getReportId)).map(report -> {
                List<OverviewLisResultPB> results = report.getResultsList().stream()
                    .map(result -> formatter.result(Reading.of(report, result)).build())
                    .sorted(formatter.displayOrder()).toList();
                return formatter.item(report).setReportId(report.getReportId())
                    .addAllResult(results).build();
            }).toList();
    }
}
