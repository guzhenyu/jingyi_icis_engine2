package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaQueries;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordDetailRepository;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 仅读已保存的主记录和明细，沿用调用方的事务。同步和补录由页面入口组织。 */
@Service
@RequiredArgsConstructor
public class BgaReader {
    /** 页面入口传入从起始分钟到结束分钟最后一微秒的闭区间。 */
    public List<PatientBgaRecord> pageRecords(
        long pid, LocalDateTime start, LocalDateTime end
    ) {
        return records.findByPidAndEffectiveTimeBetweenAndIsDeletedFalse(pid, start, end);
    }

    /** 同分钟历史记录各自绑定版本，展示与审核共用同一次批量读取的活动明细。 */
    public void fillPage(
        String deptId, List<PatientBgaRecord> page,
        /* OUT */ GetPatientBgaRecordsResp.Builder response
    ) {
        if (page.isEmpty()) return;
        Map<Long, List<PatientBgaRecordDetail>> byRecord = detailsByRecord(page);
        Set<String> codes = byRecord.values().stream().flatMap(List::stream)
            .map(PatientBgaRecordDetail::getMonitoringParamCode).collect(Collectors.toSet());
        Map<String, MonitoringParamPB> params = metadata.getMonitoringParams(deptId, codes);
        List<PatientBgaRecord> ordered = page.stream()
            .sorted(Comparator.comparing(PatientBgaRecord::getEffectiveTime).reversed()
                .thenComparing(PatientBgaRecord::getId))
            .toList();
        for (PatientBgaRecord row : ordered) {
            List<PatientBgaRecordDetail> active = byRecord.getOrDefault(row.getId(), List.of());
            response.addRecord(BgaMapper.toPatientBgaRecordPB(
                row, active, params, config.getZoneId()));
            response.putReviewVersion(row.getId(), BgaReviewVersion.of(row, active));
        }
    }

    public Map<Long, List<PatientBgaRecordDetail>> detailsByRecord(List<PatientBgaRecord> page) {
        if (page.isEmpty()) return Map.of();
        List<Long> ids = page.stream().map(PatientBgaRecord::getId).toList();
        Map<Long, List<PatientBgaRecordDetail>> byRecord = details
            .findByRecordIdInAndIsDeletedFalse(ids).stream()
            .collect(Collectors.groupingBy(PatientBgaRecordDetail::getRecordId));
        byRecord.values().forEach(group ->
            group.sort(Comparator.comparing(PatientBgaRecordDetail::getId)));
        return byRecord;
    }

    /** 评分只取动脉血，沿用精确的左闭右开窗口及保存时的原文。 */
    public Pair<ValueMetaPB, List<TimedGenericValuePB>> fetchArterialBgaRecords(
        Long pid, String deptId, String bgaCode, LocalDateTime start, LocalDateTime end
    ) {
        MonitoringParamPB param = metadata.getMonitoringParam(deptId, bgaCode);
        if (param == null) return null;
        ValueMetaPB meta = param.getValueMeta();
        if (!BgaValue.supported(meta) || !ValueMetaUtils.isNumber(meta)) {
            return new Pair<>(meta, List.of());
        }
        List<TimedGenericValuePB> values = queries.arterial(pid, bgaCode, start, end,
            rs -> BgaMapper.toTimedGenericValues(rs, config.getZoneId(), meta));
        return new Pair<>(meta, values);
    }

    /** 报表仍需账号解析签名。主表与明细来自同一条 SQL，保留原始时间与原值。 */
    public record Report(
        List<PatientBgaRecord> records,
        Map<Long, List<PatientBgaRecordDetail>> detailsByRecord
    ) {}

    /** 休宁护理单、紧凑报表按各自的左闭右开时间窗读取。 */
    public Report readReport(long pid, LocalDateTime start, LocalDateTime end) {
        return queries.report(pid, start, end, false, BgaMapper::toReport);
    }

    /** 安徽二院护理单由调用方传入班次起点加一分钟后的闭区间。 */
    public Report readReportInclusive(long pid, LocalDateTime start, LocalDateTime end) {
        return queries.report(pid, start, end, true, BgaMapper::toReport);
    }

    /** 每个监测日使用独立的半开窗口，空日也返回空列表，重叠窗口各自保留结果。 */
    public Map<StatsDayWindow, List<PatientBgaRecordPB>> readSnapshots(
        long pid, List<StatsDayWindow> windows
    ) {
        if (windows.isEmpty()) return Map.of();
        List<StatsDayWindow> days = windows.stream().distinct().toList();
        return queries.snapshot(pid,
            days.stream().map(StatsDayWindow::monitoringStartUtc).toList(),
            days.stream().map(StatsDayWindow::monitoringEndUtc).toList(),
            rs -> BgaMapper.toDailyRecords(rs, days));
    }

    private final Config config;
    private final DeptMonMetaReader metadata;
    private final PatientBgaRecordRepository records;
    private final PatientBgaRecordDetailRepository details;
    private final PatientBgaQueries queries;
}
