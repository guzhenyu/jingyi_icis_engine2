package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientTargetDailyBalance;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DailyBalancePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 患者概览只读已写回的每日出入量和目标平衡量。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DailyBalanceReader {
    public Pair<StatusCode, List<DailyBalancePB>> getDailyBalanceStats(
        Long pid, String deptId, LocalDateTime startMidnightUtc, LocalDateTime endMidnightUtc
    ) {
        Map<String, MonitoringParamPB> params = deptMonMetaReader.getMonitoringParams(
            deptId, Set.of(MonEnums.DAILY_TOTAL_INTAKE_CODE, MonEnums.DAILY_TOTAL_OUTPUT_CODE,
                MonEnums.DAILY_TOTAL_BALANCE_CODE));
        MonitoringParamPB intake = params.get(MonEnums.DAILY_TOTAL_INTAKE_CODE);
        MonitoringParamPB output = params.get(MonEnums.DAILY_TOTAL_OUTPUT_CODE);
        MonitoringParamPB balance = params.get(MonEnums.DAILY_TOTAL_BALANCE_CODE);
        if (intake == null || output == null || balance == null) {
            return new Pair<>(StatusCode.MONITORING_PARAM_CODE_NOT_EXIST, null);
        }

        // 日统计按当地午夜存储，查询包含结束日的午夜。
        LocalDateTime end = endMidnightUtc.plusMinutes(1);
        Map<LocalDateTime, DailyBalancePB.Builder> byDate = new HashMap<>();
        Set<String> codes = Set.of(
            MonEnums.DAILY_TOTAL_INTAKE_CODE, MonEnums.DAILY_TOTAL_OUTPUT_CODE);
        for (PatientMonitoringRecordStatsDaily row : dailyStats.findActiveByPidAndCodesInRange(
            pid, codes, startMidnightUtc, end)) {
            GenericValuePB value = ProtoUtils.decodeGenericValue(row.getParamValue());
            if (value == null) continue;
            DailyBalancePB.Builder day = byDate.computeIfAbsent(
                row.getEffectiveTime(), date -> DailyBalancePB.newBuilder());
            if (MonEnums.DAILY_TOTAL_INTAKE_CODE.equals(row.getMonitoringParamCode())) {
                day.setIntakeMl(ValueMetaUtils.convertToFloat(value, intake.getValueMeta()));
            } else {
                day.setOutputMl(ValueMetaUtils.convertToFloat(value, output.getValueMeta()));
            }
        }
        for (PatientTargetDailyBalance target : targets
            .findByPidAndShiftStartTimeBetweenAndIsDeletedFalse(pid, startMidnightUtc, end)) {
            Double ml = target.getTargetBalanceMl();
            byDate.computeIfAbsent(target.getShiftStartTime(), date -> DailyBalancePB.newBuilder())
                .setTargetBalanceMl(ml == null ? 0f : ml.floatValue());
        }

        List<DailyBalancePB> result = new ArrayList<>();
        byDate.forEach((date, day) -> {
            float net = day.getIntakeMl() - day.getOutputMl();
            result.add(day.setDateIso8601(TimeUtils.toIso8601String(date, config.getZoneId()))
                .setIntakeStr(format(day.getIntakeMl(), intake.getValueMeta()))
                .setOutputStr(format(day.getOutputMl(), output.getValueMeta()))
                .setBalanceMl(net)
                .setBalanceStr(format(net, balance.getValueMeta()))
                .setTargetBalanceStr(format(day.getTargetBalanceMl(), balance.getValueMeta()))
                .build());
        });
        result.sort(Comparator.comparing(DailyBalancePB::getDateIso8601));
        return new Pair<>(StatusCode.OK, result);
    }

    private static String format(float value, ValueMetaPB meta) {
        return ValueMetaUtils.getValueStrWithUnit(ValueMetaUtils.convertFloatTo(value, meta), meta);
    }

    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientMonitoringRecordStatsDailyRepository dailyStats;
    private final PatientTargetDailyBalanceRepository targets;
    private final Config config;
}
