package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import static com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes.*;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.entity.bga.BgaCategory;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PdfContext;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 两院护理单每分钟只打印一份血气。缺项留空，不从其他记录补值。 */
record Ah2BgaRow(LocalDateTime time, long id, boolean arterial, Map<String, String> cells) {
    static Collection<Ah2BgaRow> select(
        List<PatientSnapshotPB> snapshots, LocalDateTime start, LocalDateTime endExclusive,
        Ah2PdfContext ctx, Map<String, String> columns
    ) {
        Map<Long, PatientBgaRecordPB> records = new LinkedHashMap<>();
        for (PatientSnapshotPB day : snapshots) {
            for (PatientBgaRecordPB record : day.getBgaRecordsList()) {
                records.putIfAbsent(record.getId(), record);
            }
        }
        Map<LocalDateTime, Ah2BgaRow> selected = new LinkedHashMap<>();
        for (PatientBgaRecordPB record : records.values()) {
            LocalDateTime time = TimeUtils.fromIso8601String(
                record.getEffectiveTimeUtcIso8601(), "UTC");
            if (time == null) throw new IllegalStateException("血气快照缺少有效时间");
            if (time.isBefore(start) || !time.isBefore(endExclusive)) continue;
            Map<String, String> cells = new LinkedHashMap<>();
            for (BgaResultPB detail : record.getBgaResultList()) {
                String code = detail.getParamCode();
                if (StrUtils.isBlank(code) || !detail.hasValue()) continue;
                String column = columns.get(code);
                if (column == null || ctx.colMetaMap.get(column) == null) continue;
                ValueMetaPB meta = ctx.mpVmMap.get(code);
                GenericValuePB value = detail.getValue();
                if (!BgaValue.matches(value, meta)) continue;
                String text = ValueMetaUtils.extractAndFormatParamValue(value, meta);
                if (!StrUtils.isBlank(text)) cells.put(column, text);
            }
            if (cells.isEmpty()) continue;
            boolean arterial = record.getBgaCategoryId() == BgaCategory.ARTERIAL_ID;
            Ah2BgaRow row = new Ah2BgaRow(time, record.getId(), arterial, cells);
            selected.merge(BgaMinute.floor(time), row,
                (left, right) -> PRIORITY.compare(left, right) >= 0 ? left : right);
        }
        return selected.values();
    }

    // 先选有可打印项的动脉报告，同级依次取可打印项多者、时间较晚者、ID 较大者。
    private static final Comparator<Ah2BgaRow> PRIORITY = Comparator.comparing(Ah2BgaRow::arterial)
        .thenComparingInt(row -> row.cells.size())
        .thenComparing(Ah2BgaRow::time)
        .thenComparingLong(Ah2BgaRow::id);
    static final Map<String, String> ANHUI = Map.ofEntries(
        Map.entry(BGA_PH, AH2P_BGA_PH), Map.entry(BGA_PCO2, AH2P_BGA_PCO2),
        Map.entry(BGA_PO2, AH2P_BGA_PO2), Map.entry(BGA_PO2_FIO2, AH2P_BGA_PO2_FIO2),
        Map.entry(BGA_BE, AH2P_BGA_BE), Map.entry(BGA_HCO3, AH2P_BGA_HCO3),
        Map.entry(BGA_SPO2, AH2P_BGA_SPO2), Map.entry(BGA_K, AH2P_BGA_K),
        Map.entry(BGA_NA, AH2P_BGA_NA), Map.entry(BGA_CL, AH2P_BGA_CL),
        Map.entry(BGA_LAC, AH2P_BGA_LAC));
    static final Map<String, String> XIUNING = Map.of(
        BGA_PH, AH2P_BGA_PH, BGA_PCO2, AH2P_BGA_PCO2, BGA_PO2, AH2P_BGA_PO2,
        BGA_SO2, AH2P_BGA_SPO2, BGA_LAC, AH2P_BGA_LAC);
}
