package com.jingyicare.jingyi_icis_engine.service.monitorings;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class PatientMonitoringService {
    public GetPatientMonitoringRecordsResp getPatientMonitoringRecords(String requestJson) {
        GetPatientMonitoringRecordsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(
                requestJson, GetPatientMonitoringRecordsReq.newBuilder());
        } catch (Exception e) {
            log.error("解析患者监护记录查询请求失败: {}", e.getMessage());
            return GetPatientMonitoringRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED)).build();
        }
        Pair<StatusCode, PreparedMonitoringRecordsQuery> prepared =
            prepareMonitoringRecordsQuery(req);
        if (prepared.getFirst() != StatusCode.OK) {
            return GetPatientMonitoringRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(prepared.getFirst()))
                .build();
        }
        PreparedMonitoringRecordsQuery query = prepared.getSecond();
        long pid = query.pid();
        List<String> keys = new ArrayList<>();
        keys.add(LockKeys.patientMonitoringRecord(pid));
        if (query.preparation().getSyncMedicationIntake()) {
            keys.add(LockKeys.medicationOrderGroup(pid));
        }
        if (query.groupType() == MonEnums.GROUP_TYPE_BALANCE) {
            keys.add(LockKeys.patientNursingReport(pid));
        }
        try {
            return lockExecutor.execute(keys,
                () -> collectMonitoringRecordsWithMedicationLock(query));
        } catch (MonitoringRecordPreparer.PreparationFailure e) {
            return GetPatientMonitoringRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(e.status())).build();
        }
    }

    // 事务外准备布局，记录处理可以在调用方的业务事务中执行。
    public Pair<StatusCode, PreparedMonitoringRecordsQuery> prepareMonitoringRecordsQuery(
        GetPatientMonitoringRecordsReq req
    ) {
        return prepareMonitoringRecordsQuery(req, null);
    }

    public Pair<StatusCode, PreparedMonitoringRecordsQuery> prepareBalanceRecordsForStatsDay(
        GetPatientMonitoringRecordsReq req, StatsDayWindow day
    ) {
        return prepareMonitoringRecordsQuery(req, Objects.requireNonNull(day));
    }

    private Pair<StatusCode, PreparedMonitoringRecordsQuery> prepareMonitoringRecordsQuery(
        GetPatientMonitoringRecordsReq req, StatsDayWindow reportDay
    ) {
        if (!req.hasPreparation()) {
            return new Pair<>(StatusCode.INVALID_PARAM_VALUE, null);
        }

        // 获取用户信息
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("Account ID is empty.");
            return new Pair<>(StatusCode.ACCOUNT_NOT_FOUND, null);
        }

        // 解析参数
        final Long pid = req.getPid();
        final String deptId = req.getDeptId();
        final int groupType = req.getGroupType();
        if (reportDay != null && groupType != MonEnums.GROUP_TYPE_BALANCE) {
            return new Pair<>(StatusCode.INVALID_PARAM_VALUE, null);
        }
        final MonitoringRecordPreparationPB preparation = req.getPreparation();

        // 解析时间范围
        LocalDateTime startTime = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        final LocalDateTime endTime = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        if (startTime == null || endTime == null || !startTime.isBefore(endTime)) {
            log.error("Invalid time range.");
            return new Pair<>(StatusCode.INVALID_TIME_RANGE, null);
        }

        PatientRecord patient = patientReader.findById(pid).orElse(null);
        if (patient == null) {
            return new Pair<>(StatusCode.PATIENT_NOT_FOUND, null);
        }
        if (!Objects.equals(patient.getDeptId(), deptId)) {
            return new Pair<>(StatusCode.PATIENT_DEPT_MISMATCH, null);
        }

        if (groupType != MonEnums.GROUP_TYPE_BALANCE) {
            List<MonitoringGroupBetaPB> groups = patientMonMetaService.listPatientMonitoringGroups(
                pid, deptId, groupType, List.of(), account.autoAcctId());
            return new Pair<>(StatusCode.OK, new PreparedMonitoringRecordsQuery(
                pid, deptId, groupType, startTime, endTime, preparation, groups, groups,
                account.autoAcctId(), null));
        }

        if (reportDay != null) {
            BalanceRecordsQueryPlan plan = BalanceRecordsQueryPlan.forStatsDay(reportDay);
            List<String> tubeCodes = patientDrainageReader.listParamCodes(
                pid, plan.readStartUtc(), plan.readEndUtc());
            List<MonitoringGroupBetaPB> groups = patientMonMetaService.listPatientMonitoringGroups(
                pid, deptId, groupType, tubeCodes, account.autoAcctId());
            return new Pair<>(StatusCode.OK, new PreparedMonitoringRecordsQuery(
                pid, deptId, groupType, plan.readStartUtc(), plan.readEndUtc(), preparation,
                groups, groups, account.autoAcctId(), plan));
        }

        List<StatsDayWindow> days;
        try {
            days = statsDayWindowResolver.resolveBalanceWindowsOverlapping(
                deptId, startTime, endTime);
        } catch (IllegalArgumentException e) {
            log.warn("Failed to resolve balance statistics days for department {}", deptId, e);
            return new Pair<>(StatusCode.INVALID_PARAM_VALUE, null);
        }
        BalanceRecordsQueryPlan plan = BalanceRecordsQueryPlan.forDisplay(startTime, endTime, days);
        List<String> statsTubeCodes = patientDrainageReader.listParamCodes(
            pid, plan.readStartUtc(), plan.readEndUtc());
        Pair<LocalDateTime, LocalDateTime> displayRange =
            balanceDisplayRangeResolver.resolve(deptId, startTime, endTime);
        List<String> displayTubeCodes = patientDrainageReader.listParamCodes(
            pid, displayRange.getFirst(), displayRange.getSecond());
        PatientMonMetaService.BalanceGroups groups = patientMonMetaService.listPatientBalanceGroups(
            pid, deptId, displayTubeCodes, statsTubeCodes, account.autoAcctId());
        return new Pair<>(StatusCode.OK, new PreparedMonitoringRecordsQuery(
            pid, deptId, groupType, startTime, endTime, preparation, groups.statsGroups(),
            groups.displayGroups(), account.autoAcctId(), plan));
    }

    // HTTP 入口和标准报表分别在自己的 LockExecutor 事务内调用。
    @Transactional(propagation = Propagation.MANDATORY)
    public GetPatientMonitoringRecordsResp collectMonitoringRecordsWithMedicationLock(
        PreparedMonitoringRecordsQuery query
    ) {
        long pid = query.pid();
        String deptId = query.deptId();
        BalanceRecordsQueryPlan plan = query.balancePlan();
        GetPatientMonitoringRecordsResp.Builder response = GetPatientMonitoringRecordsResp
            .newBuilder().setRt(protoService.getReturnCode(StatusCode.OK));
        if (plan == null) {
            MonitoringRecordsQueryRange range =
                MonitoringRecordsQueryRange.withCustomTimePointGrace(query.startTime(),
                    query.endTime(), settingService.getDeptMonitoringSettings(deptId));
            List<PatientMonitoringTimePointPB> points =
                observationReader.listTimePoints(pid, range);
            preparer.prepareObservation(pid, deptId, range, query.preparation(),
                query.statsGroups(), points, query.accountId());
            return response.addAllCustomTimePoint(points)
                .addAllGroupRecords(observationReader.readGroups(pid, range, query.displayGroups()))
                .build();
        }

        preparer.prepareBalance(pid, deptId, plan, query.preparation(),
            query.statsGroups(), query.accountId());
        List<PatientMonitoringRecord> records = balanceReader.read(pid, plan);
        BalanceCalculator.GetGroupRecordsListArgs args =
            new BalanceCalculator.GetGroupRecordsListArgs(pid, deptId,
                plan.readStartUtc(), plan.readEndUtc(),
                deptMonMetaReader.getMonitoringParams(deptId), query.statsGroups(),
                records, query.accountId());
        // 先按完整统计日写回，再按页面原始时段和展示分组生成响应。
        balanceCalculator.storeGroupRecordsStats(args, plan.statsDays());
        args.recordList = records.stream()
            .filter(record -> !record.getEffectiveTime().isBefore(query.startTime())
                && record.getEffectiveTime().isBefore(query.endTime()))
            .toList();
        args.groupBetaList = query.displayGroups();
        args.startTime = query.startTime();
        args.endTime = query.endTime();
        return response.addAllGroupRecords(balanceCalculator.getGroupRecordsList(args)).build();
    }

    // 护理快捷项、AH2 和 Compact 已取得患者用药锁及观察记录锁。
    @Transactional(propagation = Propagation.MANDATORY)
    public List<PatientMonitoringRecord> getBalanceRecordsWithMedicationLock(
        long pid, String deptId, BalanceRecordsQueryPlan plan,
        MonitoringRecordPreparationPB preparation, List<MonitoringGroupBetaPB> statsGroups,
        String accountId
    ) {
        preparer.prepareBalance(pid, deptId, plan, preparation, statsGroups, accountId);
        return balanceReader.read(pid, plan);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<PatientMonitoringRecord> getBalanceRecordsForStatsDayWithMedicationLock(
        Long pid, String deptId, StatsDayWindow day, String accountId
    ) {
        return getBalanceRecordsWithMedicationLock(pid, deptId,
            BalanceRecordsQueryPlan.forStatsDay(day), MonitoringRecordPreparer.MEDICATION_ONLY,
            List.of(), accountId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void refreshBalanceGroupRecordStats(
        long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc,
        LocalDateTime calcTimeUtc, List<StatsDayWindow> days,
        List<MonitoringGroupBetaPB> groups, String accountId
    ) {
        BalanceRecordsQueryPlan plan = new BalanceRecordsQueryPlan(startUtc, endUtc, days);
        preparer.rebuildMedicationIntake(pid, deptId, plan, calcTimeUtc, accountId);
        List<PatientMonitoringRecord> records = balanceReader.read(pid, plan);
        BalanceCalculator.GetGroupRecordsListArgs args =
            BalanceCalculator.GetGroupRecordsListArgs.builder()
                .pid(pid).deptId(deptId).startTime(startUtc).endTime(endUtc)
                .groupBetaList(groups).recordList(records).modifiedBy(accountId)
                .build();
        balanceCalculator.rebuildGroupRecordsStats(args, days);
    }

    public AddPatientMonitoringRecordResp addPatientMonitoringRecord(String requestJson) {
        return write(requestJson, AddPatientMonitoringRecordReq.getDefaultInstance(),
            writer::addRecord, rt -> AddPatientMonitoringRecordResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updatePatientMonitoringRecord(String requestJson) {
        return write(requestJson, UpdatePatientMonitoringRecordReq.getDefaultInstance(),
            writer::updateRecord, ReturnCodeUtils::genericResponse);
    }

    public GenericResp deletePatientMonitoringRecord(String requestJson) {
        return write(requestJson, DeletePatientMonitoringRecordReq.getDefaultInstance(),
            (req, account) -> writer.deleteRecord(req.getId(), account),
            ReturnCodeUtils::genericResponse);
    }

    public AddPatientMonitoringTimePointsResp addPatientMonitoringTimePoints(String requestJson) {
        return write(requestJson, AddPatientMonitoringTimePointsReq.getDefaultInstance(),
            writer::addTimePoints,
            rt -> AddPatientMonitoringTimePointsResp.newBuilder().setRt(rt).build());
    }

    public GenericResp deletePatientMonitoringTimePoints(String requestJson) {
        return write(requestJson, DeletePatientMonitoringTimePointsReq.getDefaultInstance(),
            (req, account) -> writer.deleteTimePoint(req.getId(), account),
            ReturnCodeUtils::genericResponse);
    }

    // 仅统一 HTTP 请求解析和当前用户校验，各写入口独立决定锁、校验和返回值。
    private <Q extends Message, R> R write(
        String json, Q type, BiFunction<Q, String, R> action, Function<ReturnCode, R> error
    ) {
        Q request;
        try {
            request = ProtoUtils.parseJsonToProto(json, type.newBuilderForType());
        } catch (Exception e) {
            return error.apply(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED));
        }
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return error.apply(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND));
        }
        try {
            return action.apply(request, account.autoAcctId());
        } catch (DataAccessException | TransactionException e) {
            // 在 LockExecutor 结束事务后转换错误，保留已回滚的记录与历史。
            log.error("监护记录写入失败，操作={}", type.getDescriptorForType().getName(), e);
            return error.apply(protoService.getReturnCode(StatusCode.INTERNAL_EXCEPTION));
        }
    }

    // apacheII 评分模块中调用
    @Transactional(readOnly = true)
    public Pair<ValueMetaPB, List<TimedGenericValuePB>> fetchMonitoringItem(
        Long pid, String deptId, String monitoringCode,
        LocalDateTime queryStartUtc, LocalDateTime queryEndUtc
    ) {
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        queryEndUtc = queryEndUtc.isAfter(nowUtc) ? nowUtc : queryEndUtc;

        // 获取监测参数元数据
        MonitoringParamPB monParamPb =
            deptMonMetaReader.getMonitoringParam(deptId, monitoringCode);
        if (monParamPb == null) {
            log.error("No monitoring param found for code: {}, deptId: {}", monitoringCode, deptId);
            return null;
        }
        ValueMetaPB valueMeta = monParamPb.getValueMeta();

        List<TimedGenericValuePB> origValues = new ArrayList<>();
        for (PatientMonitoringRecord record : recordRepository
            .findByPidAndParamCodeAndEffectiveTimeRange(
                pid, monitoringCode, queryStartUtc, queryEndUtc
            ).stream()
            .sorted(Comparator.comparing(PatientMonitoringRecord::getEffectiveTime))
            .toList()
        ) {
            MonitoringValuePB monValPb = ProtoUtils.decodeMonitoringValue(record.getParamValue());
            if (monValPb == null) continue;

            origValues.add(TimedGenericValuePB.newBuilder()
                .setValue(monValPb.getValue())
                .setValueStr(ValueMetaUtils.getValueStrWithUnit(monValPb.getValue(), valueMeta))
                .setRecordedAtIso8601(TimeUtils.toIso8601String(
                    record.getEffectiveTime(), protoService.getZoneId()))
                .build());
        }

        return new Pair<ValueMetaPB, List<TimedGenericValuePB>>(valueMeta, origValues);
    }

    private static class DailyBalanceStats {
        public float intake;
        public float output;
        public float targetBalance;
        public DailyBalanceStats() { intake = 0; output = 0; targetBalance = 0; }
    }

    @Transactional(readOnly = true)
    public Pair<StatusCode, List<DailyBalancePB>> getDailyBalanceStats(
        Long pid, String deptId, ShiftSettingsPB shiftSettings,
        LocalDateTime queryStartMidnightUtc, LocalDateTime queryEndMidnightUtc,
        String accountId
    ) {
        // 查找每日入量，出量，平衡量的元数据
        Map<String, MonitoringParamPB> dailyParams = deptMonMetaReader.getMonitoringParams(
            deptId, Set.of(MonEnums.DAILY_TOTAL_INTAKE_CODE, MonEnums.DAILY_TOTAL_OUTPUT_CODE,
                MonEnums.DAILY_TOTAL_BALANCE_CODE));
        MonitoringParamPB dailyInParam = dailyParams.get(MonEnums.DAILY_TOTAL_INTAKE_CODE);
        MonitoringParamPB dailyOutParam = dailyParams.get(MonEnums.DAILY_TOTAL_OUTPUT_CODE);
        MonitoringParamPB dailyBalanceParam = dailyParams.get(MonEnums.DAILY_TOTAL_BALANCE_CODE);
        if (dailyInParam == null || dailyOutParam == null || dailyBalanceParam == null) {
            return new Pair<>(StatusCode.MONITORING_PARAM_CODE_NOT_EXIST, null);
        }
        ValueMetaPB dailyInMeta = dailyInParam.getValueMeta();
        ValueMetaPB dailyOutMeta = dailyOutParam.getValueMeta();
        ValueMetaPB dailyBalanceMeta = dailyBalanceParam.getValueMeta();

        // 初始化统计Map
        Map<LocalDateTime, DailyBalanceStats> dailyStatsMap = new HashMap<>();

        // 获取每日出入量统计
        List<PatientMonitoringRecordStatsDaily> intakeDailyStatsList = dailyStatsRepository
            .findByPidAndParamCodeAndTimeBetween(
                pid, MonEnums.DAILY_TOTAL_INTAKE_CODE,
                queryStartMidnightUtc, queryEndMidnightUtc.plusMinutes(1)
            );
        for (PatientMonitoringRecordStatsDaily stats : intakeDailyStatsList) {
            LocalDateTime date = stats.getEffectiveTime();
            GenericValuePB valuePb = ProtoUtils.decodeGenericValue(stats.getParamValue());
            if (valuePb == null) continue;
            float intakeMl = ValueMetaUtils.convertToFloat(valuePb, dailyInMeta);

            DailyBalanceStats dailyStats =
                dailyStatsMap.computeIfAbsent(date, d -> new DailyBalanceStats());
            dailyStats.intake = intakeMl;
        }
        List<PatientMonitoringRecordStatsDaily> outputDailyStatsList = dailyStatsRepository
            .findByPidAndParamCodeAndTimeBetween(
                pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE,
                queryStartMidnightUtc, queryEndMidnightUtc.plusMinutes(1)
            );
        for (PatientMonitoringRecordStatsDaily stats : outputDailyStatsList) {
            LocalDateTime date = stats.getEffectiveTime();
            GenericValuePB valuePb = ProtoUtils.decodeGenericValue(stats.getParamValue());
            if (valuePb == null) continue;
            float outputMl = ValueMetaUtils.convertToFloat(valuePb, dailyOutMeta);

            DailyBalanceStats dailyStats =
                dailyStatsMap.computeIfAbsent(date, d -> new DailyBalanceStats());
            dailyStats.output = outputMl;
        }

        // 获取目标平衡量统计
        List<PatientTargetDailyBalance> targetDailyBalanceList = targetDailyBalanceRepo
            .findByPidAndShiftStartTimeBetweenAndIsDeletedFalse(
                pid, queryStartMidnightUtc, queryEndMidnightUtc.plusMinutes(1)
            );
        for (PatientTargetDailyBalance target : targetDailyBalanceList) {
            LocalDateTime date = target.getShiftStartTime();
            DailyBalanceStats dailyStats =
                dailyStatsMap.computeIfAbsent(date, d -> new DailyBalanceStats());
            dailyStats.targetBalance = target.getTargetBalanceMl() == null ?
                0f : target.getTargetBalanceMl().floatValue();
        }

        List<DailyBalancePB> dailyBalanceList = new ArrayList<>();
        for (Map.Entry<LocalDateTime, DailyBalanceStats> entry : dailyStatsMap.entrySet()) {
            LocalDateTime date = entry.getKey();
            DailyBalanceStats stats = entry.getValue();
            float balance = stats.intake - stats.output;

            DailyBalancePB dailyPb = DailyBalancePB.newBuilder()
                .setDateIso8601(TimeUtils.toIso8601String(date, protoService.getZoneId()))
                .setIntakeMl(stats.intake)
                .setIntakeStr(getValueStr(stats.intake, dailyInMeta))
                .setOutputMl(stats.output)
                .setOutputStr(getValueStr(stats.output, dailyOutMeta))
                .setBalanceMl(balance)
                .setBalanceStr(getValueStr(balance, dailyBalanceMeta))
                .setTargetBalanceMl(stats.targetBalance)
                .setTargetBalanceStr(getValueStr(stats.targetBalance, dailyBalanceMeta))
                .build();

            dailyBalanceList.add(dailyPb);
        }
        dailyBalanceList.sort(Comparator.comparing(DailyBalancePB::getDateIso8601));
        return new Pair<>(StatusCode.OK, dailyBalanceList);
    }

    private String getValueStr(float value, ValueMetaPB valueMeta) {
        if (valueMeta == null) return "";
        GenericValuePB genericValue = ValueMetaUtils.convertFloatTo(value, valueMeta);
        return ValueMetaUtils.extractAndFormatParamValue(genericValue, valueMeta)
            + valueMeta.getUnit();
    }

    public record PreparedMonitoringRecordsQuery(
        long pid,
        String deptId,
        int groupType,
        LocalDateTime startTime,
        LocalDateTime endTime,
        MonitoringRecordPreparationPB preparation,
        List<MonitoringGroupBetaPB> statsGroups,
        List<MonitoringGroupBetaPB> displayGroups,
        String accountId,
        BalanceRecordsQueryPlan balancePlan
    ) {
        public PreparedMonitoringRecordsQuery {
            statsGroups = List.copyOf(statsGroups);
            displayGroups = List.copyOf(displayGroups);
        }
    }

    private final ConfigProtoService protoService;
    private final UserQuery userQuery;
    private final PatientReader patientReader;
    private final PatientDrainageReader patientDrainageReader;
    private final BalanceDisplayRangeResolver balanceDisplayRangeResolver;
    private final StatsDayWindowResolver statsDayWindowResolver;
    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientMonMetaService patientMonMetaService;
    private final SettingService settingService;
    private final BalanceCalculator balanceCalculator;
    private final MonitoringRecordPreparer preparer;
    private final ObservationRecordReader observationReader;
    private final BalanceRecordReader balanceReader;
    private final PatientRecordWriter writer;
    private final PatientMonitoringRecordRepository recordRepository;
    private final PatientTargetDailyBalanceRepository targetDailyBalanceRepo;
    private final PatientMonitoringRecordStatsDailyRepository dailyStatsRepository;
    private final LockExecutor lockExecutor;
}
