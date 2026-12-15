package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY, readOnly = true)
public class BalanceRecordReader {
    // 取齐计划覆盖的统计日，页面展示范围在汇总后单独裁剪。
    public List<PatientMonitoringRecord> read(long pid, RecordTimeRange range) {
        return records.findByPidAndEffectiveTimeRange(
            pid, range.startUtc(), range.endExclusiveUtc());
    }

    private final PatientMonitoringRecordRepository records;
}
