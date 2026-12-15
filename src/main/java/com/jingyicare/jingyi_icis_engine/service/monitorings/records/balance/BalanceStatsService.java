package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;

/** 调用方持锁并在同一事务内使用统计结果，避免把明细实体带到事务外。 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class BalanceStatsService {
    public BalanceStats calculateAndStore(
        BalanceQuery query, List<MonitoringGroupBetaPB> statsGroups
    ) {
        RecordQueryContext context = query.context();
        RecordTimeRange range = query.readRange();
        if (context.preparation().getSyncMedicationIntake()) {
            medication.refreshMedicationIntake(
                context.pid(), context.deptId(), range, context.accountId());
        }
        BalanceStats stats = calculate(context.pid(), range, statsGroups);
        writer.storeForQuery(stats, query.statsDays(), context.deptId(), context.accountId());
        return stats;
    }

    // 先写回完整统计日，再按请求时段和展示分组裁剪，局部查询不能覆盖全日统计。
    public BalanceStats calculateForDisplay(
        BalanceQuery query, PatientMonMetaService.BalanceGroups groups
    ) {
        BalanceStats full = calculateAndStore(query, groups.statsGroups());
        BalanceCalculationInput visible =
            full.input().forDisplay(query.requestRange(), groups.displayGroups());
        return visible == full.input() ? full : BalanceStatsCalculator.aggregate(visible);
    }

    // 用药模块已重建药液记录，并负责护理单失效。这里只重算受影响的统计。
    public void rebuildAfterMedicationChange(
        long pid, String deptId, RecordTimeRange range, List<StatsDayWindow> days,
        List<MonitoringGroupBetaPB> groups, String accountId
    ) {
        writer.rebuildForMedication(calculate(pid, range, groups), days, deptId, accountId);
    }

    private BalanceStats calculate(
        long pid, RecordTimeRange range, List<MonitoringGroupBetaPB> groups
    ) {
        BalanceCalculationInput input = BalanceCalculationInput.fromRecords(
            pid, range, groups, reader.read(pid, range));
        return BalanceStatsCalculator.aggregate(input);
    }

    private final MedicationIntakeService medication;
    private final BalanceRecordReader reader;
    private final BalanceStatsWriter writer;
}
