package com.jingyicare.jingyi_icis_engine.service.monitorings.records.snapshot;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 为统一计算器装配整段快照输入。仅刷新快照，不补写药液、小时合计或日统计。 */
@Service
@RequiredArgsConstructor
public class BalanceSnapshotReader {
    public record Result(
        BalanceCalculationInput input, LocalDateTime cutoffUtc,
        List<BalanceMedicationReader.Detail> medicationHours,
        Set<String> reloadedCodes, boolean hasGap
    ) {}

    public Result read(BalanceQuery query, PatientMonMetaService.BalanceGroups groups) {
        RecordQueryContext context = query.context();
        if (context.preparation().getSyncDeviceData()) {
            throw new IllegalArgumentException("出入量不支持同步设备");
        }
        Map<String, MonitoringParamPB> params = new HashMap<>();
        addParams(groups.statsGroups(), params);
        if (groups.statsGroups() != groups.displayGroups()) {
            addParams(groups.displayGroups(), params);
        }
        return locks.execute(MonitoringRecordLocks.snapshotRead(context.pid()), () -> {
            LocalDateTime cutoff = TimeUtils.getNowUtc();
            List<PatientSnapshotPB> batch = snapshots.getBalanceDaysInTransaction(
                context.pid(), context.deptId(), query.statsDays(), cutoff);
            boolean sync = context.preparation().getSyncMedicationIntake();
            MonitoringSnapshotFacts.Result source = facts.balance(
                context.pid(), query.readRange(), params.keySet(), batch, !sync);
            List<MonitoringRecordFact> records = new ArrayList<>(source.records());
            List<BalanceMedicationReader.Detail> hours = List.of();
            if (sync) {
                BalanceMedicationReader.Result projected = medication.read(
                    query, params, batch, source, cutoff);
                records.addAll(projected.records());
                hours = projected.details();
            }
            BalanceCalculationInput input = BalanceCalculationInput.fromRecords(
                context.pid(), query.readRange(), groups.statsGroups(), records);
            return new Result(input, cutoff, hours, source.reloadedCodes(), source.hasGap());
        });
    }

    private static void addParams(
        List<MonitoringGroupBetaPB> groups, /* OUT */ Map<String, MonitoringParamPB> params
    ) {
        for (MonitoringGroupBetaPB group : groups) {
            int role = group.getBalanceRole();
            if (role != MonEnums.BALANCE_TYPE_IN && role != MonEnums.BALANCE_TYPE_OUT) continue;
            for (MonitoringParamPB param : group.getParamList()) {
                if (!MonEnums.isHourlyTotal(param.getCode())) {
                    params.putIfAbsent(param.getCode(), param);
                }
            }
        }
    }

    private final LockExecutor locks;
    private final SnapshotService snapshots;
    private final MonitoringSnapshotFacts facts;
    private final BalanceMedicationReader medication;
}
