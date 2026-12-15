package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats.*;
import com.jingyicare.jingyi_icis_engine.service.reports.common.*;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.MonitoringRecordUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 在调用方持锁的事务内差量更新时点及日合计。无明细时仍要清理旧合计。 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class BalanceStatsWriter {
    public BalanceStatsWriter(
        Config config, DeptMonMetaReader metadata, MonitoringRecordUtils records,
        PatientNursingReportInvalidationService reports
    ) {
        this.zoneId = config.getZoneId();
        this.metadata = metadata;
        this.records = records;
        this.reports = reports;
    }

    public void storeForQuery(
        BalanceStats stats, List<StatsDayWindow> days, String deptId, String accountId
    ) {
        if (store(stats, days, deptId, accountId, Mode.QUERY)) {
            BalanceCalculationInput input = stats.input();
            reports.updateLatestDataTime(input.pid(), deptId, input.range().startUtc(),
                input.range().endExclusiveUtc(), TimeUtils.getNowUtc());
        }
    }

    public void rebuildForMedication(
        BalanceStats stats, List<StatsDayWindow> days, String deptId, String accountId
    ) {
        // 用药重建覆盖整个日期区间，护理单由外层统一失效。
        store(stats, days, deptId, accountId, Mode.MEDICATION_REBUILD);
    }

    private boolean store(
        BalanceStats stats, List<StatsDayWindow> days, String deptId, String accountId,
        Mode mode
    ) {
        BalanceCalculationInput input = stats.input();
        Set<LocalDateTime> selectedDays = mode == Mode.MEDICATION_REBUILD ? null
            : days.stream().map(StatsDayWindow::dayMidnightUtc).collect(Collectors.toSet());
        boolean hourlyUpdated = false;
        for (Group group : stats.groups()) {
            boolean intake = group.meta().getBalanceRole() == MonEnums.BALANCE_TYPE_IN;
            String hourlyCode = intake ? MonEnums.NET_HOURLY_IN_CODE : MonEnums.NET_HOURLY_OUT_CODE;
            TimeSeries series = group.series();
            hourlyUpdated |= records.saveBalanceSumRecordsInTransaction(
                input.range().startUtc(), input.range().endExclusiveUtc(), accountId,
                input.pid(), deptId, hourlyCode, series.meta(), hourlyTotals(group));

            if (days.isEmpty()) continue;
            String dailyCode = intake
                ? MonEnums.DAILY_TOTAL_INTAKE_CODE : MonEnums.DAILY_TOTAL_OUTPUT_CODE;
            MonitoringParamPB daily = metadata.getMonitoringParam(deptId, dailyCode);
            if (daily == null) continue;
            Map<LocalDateTime, Float> totals = new HashMap<>();
            for (BalanceStatsCalculator.DayTotal day : BalanceStatsCalculator.dailyTotals(
                series, days, input.range().endExclusiveUtc()
            )) {
                // 查询保留实记零，用药重建还要补齐中间空日。
                if (mode == Mode.MEDICATION_REBUILD || day.hasSamples()) {
                    totals.put(day.midnightUtc(), day.value());
                }
            }
            records.saveDailyStatsInTransaction(
                days.getFirst().dayMidnightUtc(), nextMidnight(days.getLast()), accountId,
                input.pid(), deptId, dailyCode, daily.getValueMeta(), totals, selectedDays);
        }
        return hourlyUpdated;
    }

    // 差量写入按 HashMap 遍历顺序分配新记录 ID。按原项目顺序建键，保留哈希冲突时的
    // 批写顺序。合计值只从有序序列取得，索引在本次写入结束后即可释放。
    private static Map<LocalDateTime, GenericValuePB> hourlyTotals(Group group) {
        Map<LocalDateTime, GenericValuePB> totals = new HashMap<>();
        for (Item item : group.items()) {
            if (item.total() == null) continue;
            for (MonitoringRecordFact record : item.records()) {
                totals.put(record.effectiveTime(), null);
            }
        }
        for (TimeValue entry : group.series().values()) {
            totals.put(entry.time(), entry.value());
        }
        return totals;
    }

    private LocalDateTime nextMidnight(StatsDayWindow day) {
        LocalDate date = TimeUtils.getLocalDateTimeFromUtc(day.dayMidnightUtc(), zoneId)
            .toLocalDate();
        return TimeUtils.getDayMidnightUtc(date.plusDays(1), ZoneId.of(zoneId));
    }

    private enum Mode { QUERY, MEDICATION_REBUILD }

    private final String zoneId;
    private final DeptMonMetaReader metadata;
    private final MonitoringRecordUtils records;
    private final PatientNursingReportInvalidationService reports;
}
