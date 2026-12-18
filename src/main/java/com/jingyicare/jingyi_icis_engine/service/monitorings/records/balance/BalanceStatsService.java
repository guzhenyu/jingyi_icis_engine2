package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.BalanceExclusions;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;

/** 调用方持锁，在同一事务内准备药液、读取事实、计算并写回统计。 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class BalanceStatsService {
    public BalanceStats calculateAndStore(
        BalanceQuery query, List<MonitoringGroupBetaPB> statsGroups
    ) {
        return calculateAndStore(
            query, PatientMonMetaService.BalanceGroups.shared(statsGroups), null);
    }

    // 护理单可传入本次出单的排除名单，其他查询在同步时读取当前科室配置。
    public BalanceStats calculateAndStore(
        BalanceQuery query, PatientMonMetaService.BalanceGroups groups, BalanceExclusions exclusions
    ) {
        RecordQueryContext context = query.context();
        RecordTimeRange range = query.readRange();
        if (context.preparation().getSyncMedicationIntake()) {
            medication.refreshMedicationIntake(
                context.pid(), context.deptId(), range, context.accountId(), exclusions);
        }
        return storeActual(query, groups);
    }

    // 护理记录单按登记时段展示单次给药。写回、快照和普通出入量仍只使用实际发生的量。
    public BalanceStats calculateForNursingReport(
        BalanceQuery query, List<MonitoringGroupBetaPB> statsGroups
    ) {
        RecordQueryContext context = query.context();
        List<MonitoringRecordFact> replacements = medication.refreshForNursingReport(
            context.pid(), context.deptId(), query.readRange(), context.accountId());
        BalanceStats actual = storeActual(query, PatientMonMetaService.BalanceGroups.shared(
            statsGroups));
        if (replacements.isEmpty()) return actual;
        return BalanceStatsCalculator.aggregate(actual.input().withReportIntake(replacements));
    }

    private BalanceStats storeActual(
        BalanceQuery query, PatientMonMetaService.BalanceGroups groups
    ) {
        RecordQueryContext context = query.context();
        BalanceStats stats = calculate(context.pid(), query.readRange(), groups);
        writer.storeForQuery(stats, query.statsDays(), context.deptId(), context.accountId());
        return stats;
    }

    // 先写回完整统计日，再按请求时段和展示分组裁剪，局部查询不能覆盖全日统计。
    public BalanceStats calculateForDisplay(
        BalanceQuery query, PatientMonMetaService.BalanceGroups groups
    ) {
        BalanceStats full = calculateAndStore(query, groups, null);
        BalanceCalculationInput visible =
            full.input().forDisplay(query.requestRange(), groups.displayGroups());
        return visible == full.input() ? full : BalanceStatsCalculator.aggregate(visible);
    }

    // 用药模块已重建药液记录，并负责护理单失效。这里只重算受影响的统计。
    public void rebuildAfterMedicationChange(
        long pid, String deptId, RecordTimeRange range, List<StatsDayWindow> days,
        List<MonitoringGroupBetaPB> groups, String accountId
    ) {
        BalanceStats stats = calculate(pid, range,
            PatientMonMetaService.BalanceGroups.shared(groups));
        writer.rebuildForMedication(stats, days, deptId, accountId);
    }

    private BalanceStats calculate(
        long pid, RecordTimeRange range, PatientMonMetaService.BalanceGroups groups
    ) {
        BalanceCalculationInput input = BalanceCalculationInput.fromRecords(
            pid, range, groups.statsGroups(), reader.read(pid, range, groups.recordCodes()));
        return BalanceStatsCalculator.aggregate(input);
    }

    private final MedicationIntakeService medication;
    private final BalanceRecordReader reader;
    private final BalanceStatsWriter writer;
}
