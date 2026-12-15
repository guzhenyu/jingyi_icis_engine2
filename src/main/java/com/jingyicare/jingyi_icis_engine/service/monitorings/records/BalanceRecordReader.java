package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.util.Comparator;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY, readOnly = true)
public class BalanceRecordReader {
    // 统计和展示需要的编码一起读取，每行只在数据库边界解码一次。
    public List<MonitoringRecordFact> read(
        long pid, RecordTimeRange range, List<String> codes
    ) {
        if (codes.isEmpty()) return List.of();
        return records.findByPidAndParamCodesAndEffectiveTimeRange(
            pid, codes, range.startUtc(), range.endExclusiveUtc()).stream()
            .map(MonMapper::toMonitoringRecordFact).toList();
    }

    // 快照按完整出入量日取候选实记，保留同一分钟内的每个原始时点和记录 ID。
    public List<MonitoringRecordFact> readSourceFacts(
        long pid, RecordTimeRange range, List<String> codes
    ) {
        if (codes.isEmpty()) return List.of();
        List<MonitoringRecordFact> facts = MonMapper.toSourceFacts(
            records.findByPidAndParamCodesAndEffectiveTimeRange(
                pid, codes, range.startUtc(), range.endExclusiveUtc()));
        facts.sort(Comparator.comparing(MonitoringRecordFact::effectiveTime)
            .thenComparingLong(MonitoringRecordFact::recordId));
        return facts;
    }

    private final PatientMonitoringRecordRepository records;
}
