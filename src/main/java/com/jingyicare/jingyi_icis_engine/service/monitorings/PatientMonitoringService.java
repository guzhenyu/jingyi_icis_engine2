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
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceRecordCollector;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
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
            return queryError(StatusCode.PARSE_JSON_FAILED);
        }

        if (req.getGroupType() == MonEnums.GROUP_TYPE_BALANCE) {
            return getPageBalanceRecords(req);
        }
        Pair<StatusCode, ObservationQuery> prepared = prepareObservationQuery(req);
        if (prepared.getFirst() != StatusCode.OK) return queryError(prepared.getFirst());

        ObservationQuery query = prepared.getSecond();
        List<MonitoringGroupBetaPB> groups = loadObservationGroups(query, req.getGroupType());
        try {
            return lockExecutor.execute(recordLockKeys(query),
                () -> collectObservationInTransaction(query, groups));
        } catch (DeviceRecordCollector.CollectionFailure e) {
            return queryError(e.status());
        }
    }

    private GetPatientMonitoringRecordsResp getPageBalanceRecords(
        GetPatientMonitoringRecordsReq req
    ) {
        RecordTimeRange range = requestRange(req);
        Pair<StatusCode, RecordQueryContext> validated = validateQueryContext(req, range);
        if (validated.getFirst() != StatusCode.OK) return queryError(validated.getFirst());

        RecordQueryContext context = validated.getSecond();
        List<StatsDayWindow> days;
        try {
            days = statsDayWindowResolver.resolveBalanceWindowsOverlapping(
                context.deptId(), range.startUtc(), range.endExclusiveUtc());
        } catch (IllegalArgumentException e) {
            log.warn("出入量统计窗口配置无效，科室 {}", context.deptId(), e);
            return queryError(StatusCode.INVALID_PARAM_VALUE);
        }

        BalanceQuery query = new BalanceQuery(context, range, days);
        PatientMonMetaService.BalanceGroups groups = loadPageBalanceGroups(query);
        return lockExecutor.execute(recordLockKeys(query),
            () -> collectBalanceRecordsInTransaction(query, groups));
    }

    private GetPatientMonitoringRecordsResp queryError(StatusCode status) {
        return GetPatientMonitoringRecordsResp.newBuilder()
            .setRt(protoService.getReturnCode(status)).build();
    }

    public static List<String> recordLockKeys(ObservationQuery query) {
        // 仅采集期间与绑定、转绑和解绑共用患者绑定锁，避免多批读取跨越绑定变更。
        long pid = query.context().pid();
        String records = LockKeys.patientMonitoringRecord(pid);
        return query.context().preparation().getSyncDeviceData()
            ? List.of(records, LockKeys.patientDeviceBindings(pid)) : List.of(records);
    }

    // 出入量查询会写回统计并按需使护理单失效，只有刷新药液时才需要用药锁。
    public static List<String> recordLockKeys(BalanceQuery query) {
        long pid = query.context().pid();
        String records = LockKeys.patientMonitoringRecord(pid);
        String report = LockKeys.patientNursingReport(pid);
        return query.context().preparation().getSyncMedicationIntake()
            ? List.of(records, report, LockKeys.medicationOrderGroup(pid))
            : List.of(records, report);
    }

    public Pair<StatusCode, ObservationQuery> prepareObservationQuery(
        GetPatientMonitoringRecordsReq req
    ) {
        if (req.getGroupType() == MonEnums.GROUP_TYPE_BALANCE) {
            return new Pair<>(StatusCode.INVALID_PARAM_VALUE, null);
        }
        RecordTimeRange range = requestRange(req);
        Pair<StatusCode, RecordQueryContext> validated = validateQueryContext(req, range);
        if (validated.getFirst() != StatusCode.OK) return new Pair<>(validated.getFirst(), null);
        return new Pair<>(StatusCode.OK, new ObservationQuery(validated.getSecond(), range));
    }

    // 标准平衡单校验原请求，实际查询使用所选日期的完整统计日。
    public Pair<StatusCode, BalanceQuery> prepareBalanceQueryForStatsDay(
        GetPatientMonitoringRecordsReq req, StatsDayWindow day
    ) {
        if (req.getGroupType() != MonEnums.GROUP_TYPE_BALANCE) {
            return new Pair<>(StatusCode.INVALID_PARAM_VALUE, null);
        }
        Pair<StatusCode, RecordQueryContext> validated =
            validateQueryContext(req, requestRange(req));
        if (validated.getFirst() != StatusCode.OK) return new Pair<>(validated.getFirst(), null);
        return new Pair<>(StatusCode.OK, BalanceQuery.forStatsDay(validated.getSecond(), day));
    }

    private static RecordTimeRange requestRange(GetPatientMonitoringRecordsReq req) {
        LocalDateTime start = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        LocalDateTime end = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        if (start == null || end == null || !start.isBefore(end)) return null;
        return new RecordTimeRange(start, end);
    }

    private Pair<StatusCode, RecordQueryContext> validateQueryContext(
        GetPatientMonitoringRecordsReq req, RecordTimeRange range
    ) {
        MonitoringRecordPreparationPB preparation = req.getPreparation();
        boolean balance = req.getGroupType() == MonEnums.GROUP_TYPE_BALANCE;
        boolean wrongSource = balance
            ? preparation.getSyncDeviceData() : preparation.getSyncMedicationIntake();
        if (!req.hasPreparation() || wrongSource) {
            return new Pair<>(StatusCode.INVALID_PARAM_VALUE, null);
        }
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return new Pair<>(StatusCode.ACCOUNT_NOT_FOUND, null);
        if (range == null) return new Pair<>(StatusCode.INVALID_TIME_RANGE, null);

        PatientRecord patient = patientReader.findById(req.getPid()).orElse(null);
        if (patient == null) return new Pair<>(StatusCode.PATIENT_NOT_FOUND, null);
        if (!Objects.equals(patient.getDeptId(), req.getDeptId())) {
            return new Pair<>(StatusCode.PATIENT_DEPT_MISMATCH, null);
        }
        return new Pair<>(StatusCode.OK, new RecordQueryContext(
            req.getPid(), req.getDeptId(), account.autoAcctId(), preparation));
    }

    // 事务外装配分组。标准观察单的记录分组与报表表头分开读取。
    public List<MonitoringGroupBetaPB> loadObservationGroups(
        ObservationQuery query, int groupType
    ) {
        RecordQueryContext context = query.context();
        return List.copyOf(patientMonMetaService.listPatientMonitoringGroups(
            context.pid(), context.deptId(), groupType, List.of(), context.accountId()));
    }

    private PatientMonMetaService.BalanceGroups loadPageBalanceGroups(BalanceQuery query) {
        RecordQueryContext context = query.context();
        List<String> statsTubeCodes = listTubeCodes(context.pid(), query.readRange());
        RecordTimeRange layoutRange = balanceDisplayRangeResolver.resolve(
            context.deptId(), query.requestRange());
        List<String> displayTubeCodes = layoutRange.equals(query.readRange())
            ? statsTubeCodes : listTubeCodes(context.pid(), layoutRange);
        return patientMonMetaService.listPatientBalanceGroups(context.pid(), context.deptId(),
            displayTubeCodes, statsTubeCodes, context.accountId());
    }

    // 标准平衡单和护理快捷项只按统计范围选管道，展示与统计使用同一套分组。
    public PatientMonMetaService.BalanceGroups loadStatsBalanceGroups(BalanceQuery query) {
        RecordQueryContext context = query.context();
        List<MonitoringGroupBetaPB> groups = patientMonMetaService.listPatientMonitoringGroups(
            context.pid(), context.deptId(), MonEnums.GROUP_TYPE_BALANCE,
            listTubeCodes(context.pid(), query.readRange()), context.accountId());
        return PatientMonMetaService.BalanceGroups.shared(groups);
    }

    private List<String> listTubeCodes(long pid, RecordTimeRange range) {
        return patientDrainageReader.listParamCodes(pid, range.startUtc(), range.endExclusiveUtc());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public GetPatientMonitoringRecordsResp collectObservationInTransaction(
        ObservationQuery query, List<MonitoringGroupBetaPB> groups
    ) {
        RecordQueryContext context = query.context();
        DeptMonitoringSettingsPB settings =
            settingService.getDeptMonitoringSettings(context.deptId());
        RecordTimeRange readRange = query.readRange(settings);
        List<PatientMonitoringTimePoint> points =
            observationReader.listTimePoints(context.pid(), readRange);
        if (context.preparation().getSyncDeviceData()) {
            deviceCollector.collect(query, settings, groups, points.stream()
                .map(PatientMonitoringTimePoint::getTimePoint).toList());
        }
        String zoneId = protoService.getZoneId();
        return GetPatientMonitoringRecordsResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .addAllCustomTimePoint(points.stream()
                .map(point -> MonMapper.toPatientMonitoringTimePointPB(point, zoneId)).toList())
            .addAllGroupRecords(observationReader.readGroups(context.pid(), readRange, groups))
            .build();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public GetPatientMonitoringRecordsResp collectBalanceRecordsInTransaction(
        BalanceQuery query, PatientMonMetaService.BalanceGroups groups
    ) {
        return withBalanceStatsInTransaction(query, groups, (stats, params) ->
            GetPatientMonitoringRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.OK))
                .addAllGroupRecords(balanceMapper.toGroupRecords(stats, params))
                .build());
    }

    // 先按完整统计日写回，再为页面、标准报表或护理快捷项裁剪展示数据。
    @Transactional(propagation = Propagation.MANDATORY)
    public <T> T withBalanceStatsInTransaction(
        BalanceQuery query, PatientMonMetaService.BalanceGroups groups,
        BiFunction<BalanceStats, Map<String, MonitoringParamPB>, T> render
    ) {
        BalanceStats full = collectAndStoreBalance(query, groups.statsGroups());
        BalanceCalculationInput input = full.input();
        BalanceCalculationInput visible =
            input.forDisplay(query.requestRange(), groups.displayGroups());
        BalanceStats display = visible == input ? full : BalanceStatsCalculator.aggregate(visible);
        return render.apply(display,
            deptMonMetaReader.getMonitoringParams(query.context().deptId()));
    }

    // AH2 和 Compact 已装配好分组和参数，只同步用药，并由调用方持有业务锁。
    @Transactional(propagation = Propagation.MANDATORY)
    public BalanceStats collectBalanceForStatsDayInTransaction(
        long pid, String deptId, String accountId, StatsDayWindow day,
        List<MonitoringGroupBetaPB> groups
    ) {
        if (day.dayMidnightUtc() == null) {
            throw new IllegalArgumentException("出入量报表必须指定统计日");
        }
        RecordQueryContext context = new RecordQueryContext(
            pid, deptId, accountId, RecordQueryContext.MEDICATION_ONLY);
        BalanceQuery query = BalanceQuery.forStatsDay(context, day);
        return collectAndStoreBalance(query, groups);
    }

    private BalanceStats collectAndStoreBalance(
        BalanceQuery query, List<MonitoringGroupBetaPB> statsGroups
    ) {
        RecordQueryContext context = query.context();
        RecordTimeRange range = query.readRange();
        if (context.preparation().getSyncMedicationIntake()) {
            medication.refreshMedicationIntake(
                context.pid(), context.deptId(), range, context.accountId());
        }
        BalanceStats stats = readAndCalculateBalance(context.pid(), range, statsGroups);
        balanceStatsWriter.storeForQuery(
            stats, query.statsDays(), context.deptId(), context.accountId());
        return stats;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void rebuildBalanceStatsForMedication(
        long pid, String deptId, RecordTimeRange range, List<StatsDayWindow> days,
        List<MonitoringGroupBetaPB> groups, String accountId
    ) {
        BalanceStats stats = readAndCalculateBalance(pid, range, groups);
        balanceStatsWriter.rebuildForMedication(stats, days, deptId, accountId);
    }

    private BalanceStats readAndCalculateBalance(
        long pid, RecordTimeRange range, List<MonitoringGroupBetaPB> groups
    ) {
        BalanceCalculationInput input = BalanceCalculationInput.fromRecords(
            pid, range, groups, balanceReader.read(pid, range));
        return BalanceStatsCalculator.aggregate(input);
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

    private final ConfigProtoService protoService;
    private final UserQuery userQuery;
    private final PatientReader patientReader;
    private final PatientDrainageReader patientDrainageReader;
    private final BalanceDisplayRangeResolver balanceDisplayRangeResolver;
    private final StatsDayWindowResolver statsDayWindowResolver;
    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientMonMetaService patientMonMetaService;
    private final SettingService settingService;
    private final BalanceRecordMapper balanceMapper;
    private final BalanceStatsWriter balanceStatsWriter;
    private final DeviceRecordCollector deviceCollector;
    private final MedicationIntakeService medication;
    private final ObservationRecordReader observationReader;
    private final BalanceRecordReader balanceReader;
    private final PatientRecordWriter writer;
    private final PatientMonitoringRecordRepository recordRepository;
    private final PatientTargetDailyBalanceRepository targetDailyBalanceRepo;
    private final PatientMonitoringRecordStatsDailyRepository dailyStatsRepository;
    private final LockExecutor lockExecutor;
}
