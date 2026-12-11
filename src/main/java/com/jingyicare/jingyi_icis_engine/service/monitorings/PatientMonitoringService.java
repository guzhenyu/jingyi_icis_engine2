package com.jingyicare.jingyi_icis_engine.service.monitorings;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.google.protobuf.util.JsonFormat;
import lombok.*;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceDisplayRangeResolver;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceRecordsQueryPlan;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.patients.*;
import com.jingyicare.jingyi_icis_engine.service.reports.*;
import com.jingyicare.jingyi_icis_engine.service.reports.common.PatientNursingReportInvalidationService;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.shifts.*;
import com.jingyicare.jingyi_icis_engine.service.tubes.*;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Service
@Slf4j
public class PatientMonitoringService {
    public PatientMonitoringService(
        @Autowired ConfigProtoService protoService,
        @Autowired ConfigShiftUtils shiftUtils,
        @Autowired UserQuery userQuery,
        @Autowired PatientReader patientReader,
        @Autowired PatientDrainageReader patientDrainageReader,
        BalanceDisplayRangeResolver balanceDisplayRangeResolver,
        StatsDayWindowResolver statsDayWindowResolver,
        @Autowired MedicationIntakeService medMonitoringService,
        @Autowired MonitoringConfig monitoringConfig,
        @Autowired DeptMonMetaReader deptMonMetaReader,
        @Autowired PatientMonMetaService patientMonMetaService,
        @Autowired SettingService settingService,
        @Autowired BalanceCalculator balanceCalculator,
        @Autowired DeviceDataFetcher deviceDataFetcher,
        @Autowired MonitoringRecordUtils monitoringRecordUtils,
        @Autowired PatientNursingReportInvalidationService pnrUtils,
        @Autowired PatientMonitoringRecordRepository recordRepository,
        @Autowired PatientTargetDailyBalanceRepository targetDailyBalanceRepo,
        @Autowired PatientMonitoringTimePointRepository timePointRepository,
        @Autowired PatientMonitoringRecordStatsDailyRepository dailyStatsRepository,
        LockExecutor lockExecutor,
        JdbcTemplate jdbcTemplate
    ) {
        this.ZONE_ID = protoService.getConfig().getZoneId();
        this.protoService = protoService;
        this.shiftUtils = shiftUtils;
        this.userQuery = userQuery;
        this.patientReader = patientReader;
        this.patientDrainageReader = patientDrainageReader;
        this.balanceDisplayRangeResolver = balanceDisplayRangeResolver;
        this.statsDayWindowResolver = statsDayWindowResolver;
        this.medMonitoringService = medMonitoringService;
        this.monitoringConfig = monitoringConfig;
        this.deptMonMetaReader = deptMonMetaReader;
        this.patientMonMetaService = patientMonMetaService;
        this.settingService = settingService;
        this.balanceCalculator = balanceCalculator;
        this.deviceDataFetcher = deviceDataFetcher;
        this.monitoringRecordUtils = monitoringRecordUtils;
        this.pnrUtils = pnrUtils;

        this.recordRepository = recordRepository;
        this.targetDailyBalanceRepo = targetDailyBalanceRepo;
        this.timePointRepository = timePointRepository;
        this.dailyStatsRepository = dailyStatsRepository;
        this.lockExecutor = lockExecutor;
        this.jdbcTemplate = jdbcTemplate;
    }

    public static class GetMonitoringRecordsResult {
        public StatusCode statusCode;
        public boolean isBalanceGroups;
        public LocalDateTime recordsQueryStartUtc;
        public LocalDateTime recordsQueryEndUtc;
        public List<LocalDateTime> balanceStatTimeUtcHistory;
        public List<MonitoringGroupBetaPB> groupBetaList;
        public List<PatientMonitoringTimePointPB> customTimePoints;
        public List<PatientMonitoringRecord> recordList;

        public GetMonitoringRecordsResult() {
            this.statusCode = StatusCode.OK;
            this.isBalanceGroups = false;
            this.recordsQueryStartUtc = null;
            this.recordsQueryEndUtc = null;
            this.balanceStatTimeUtcHistory = new ArrayList<>();
            this.groupBetaList = new ArrayList<>();
            this.customTimePoints = new ArrayList<>();
            this.recordList = new ArrayList<>();
        }
    }

    public GetPatientMonitoringRecordsResp getPatientMonitoringRecords(String requestJson) {
        Pair<StatusCode, PreparedMonitoringRecordsQuery> prepared =
            prepareMonitoringRecordsQuery(requestJson);
        if (prepared.getFirst() != StatusCode.OK) {
            return GetPatientMonitoringRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(prepared.getFirst()))
                .build();
        }
        PreparedMonitoringRecordsQuery query = prepared.getSecond();
        long pid = query.pid();
        List<String> keys = new ArrayList<>(List.of(
            LockKeys.medicationOrderGroup(pid), LockKeys.patientMonitoringRecord(pid)));
        if (query.groupType() == MonEnums.GROUP_TYPE_BALANCE) {
            keys.add(LockKeys.patientNursingReport(pid));
        }
        return lockExecutor.execute(keys, () -> collectMonitoringRecordsWithMedicationLock(query));
    }

    // 事务外准备布局，记录处理可以在调用方的业务事务中执行。
    public Pair<StatusCode, PreparedMonitoringRecordsQuery> prepareMonitoringRecordsQuery(
        String requestJson
    ) {
        return prepareMonitoringRecordsQuery(requestJson, null);
    }

    public Pair<StatusCode, PreparedMonitoringRecordsQuery> prepareBalanceRecordsForStatsDay(
        String requestJson, StatsDayWindow day
    ) {
        return prepareMonitoringRecordsQuery(requestJson, Objects.requireNonNull(day));
    }

    private Pair<StatusCode, PreparedMonitoringRecordsQuery> prepareMonitoringRecordsQuery(
        String requestJson, StatsDayWindow reportDay
    ) {
        GetPatientMonitoringGroupsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(
                requestJson, GetPatientMonitoringGroupsReq.newBuilder());
        } catch (Exception e) {
            log.error("Failed to parse JSON: {}", e.getMessage());
            return new Pair<>(StatusCode.PARSE_JSON_FAILED, null);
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
        final boolean syncDeviceData = req.getSyncDeviceData();

        // 解析时间范围
        final LocalDateTime startTime = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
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
                pid, deptId, groupType, startTime, endTime, syncDeviceData, groups, groups,
                account.autoAcctId(), null));
        }

        if (reportDay != null) {
            BalanceRecordsQueryPlan plan = BalanceRecordsQueryPlan.forStatsDay(reportDay);
            List<String> tubeCodes = patientDrainageReader.listParamCodes(
                pid, plan.readStartUtc(), plan.readEndUtc());
            List<MonitoringGroupBetaPB> groups = patientMonMetaService.listPatientMonitoringGroups(
                pid, deptId, groupType, tubeCodes, account.autoAcctId());
            return new Pair<>(StatusCode.OK, new PreparedMonitoringRecordsQuery(
                pid, deptId, groupType, plan.readStartUtc(), plan.readEndUtc(), syncDeviceData,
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
            pid, deptId, groupType, startTime, endTime, syncDeviceData, groups.statsGroups(),
            groups.displayGroups(), account.autoAcctId(), plan));
    }

    public GetPatientMonitoringRecordsResp collectMonitoringRecordsWithMedicationLock(
        PreparedMonitoringRecordsQuery query
    ) {
        long pid = query.pid();
        String deptId = query.deptId();
        LocalDateTime startTime = query.startTime();
        LocalDateTime endTime = query.endTime();
        String accountId = query.accountId();
        GetMonitoringRecordsResult recordsResult;
        BalanceRecordsQueryPlan balancePlan = query.balancePlan();
        if (balancePlan == null) {
            recordsResult = getMonitoringRecordsWithMedicationLock(
                pid, deptId, query.groupType(), startTime, endTime, query.syncDeviceData(),
                query.statsGroups(), accountId);
        } else {
            recordsResult = getBalanceRecordsWithMedicationLock(
                pid, deptId, balancePlan, query.syncDeviceData(), query.statsGroups(), accountId);
        }
        if (recordsResult.statusCode != StatusCode.OK) {
            log.error("Failed to get monitoring records: {}", recordsResult.statusCode);
            return GetPatientMonitoringRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(recordsResult.statusCode))
                .build();
        }

        // 获取分组数据
        BalanceCalculator.GetGroupRecordsListArgs args = new BalanceCalculator.GetGroupRecordsListArgs(
            pid, deptId,
            recordsResult.recordsQueryStartUtc,
            recordsResult.recordsQueryEndUtc,
            recordsResult.balanceStatTimeUtcHistory,
            deptMonMetaReader.getMonitoringParams(deptId),
            recordsResult.groupBetaList,
            recordsResult.recordList,
            accountId
        );
        List<MonitoringGroupRecordsPB> groupRecordsList = null;
        if (balancePlan != null) {
            balanceCalculator.storeGroupRecordsStats(args, balancePlan.statsDays());
            // 将观察项记录集重新限制在[startTime, endTime)之内
            List<PatientMonitoringRecord> recordList = recordsResult.recordList.stream()
                .filter(record -> !record.getEffectiveTime().isBefore(startTime) &&
                    record.getEffectiveTime().isBefore(endTime)
                ).toList();
            args.recordList = recordList;
            args.groupBetaList = query.displayGroups();
            args.startTime = startTime;
            args.endTime = endTime;
            // 统计汇总
            groupRecordsList = balanceCalculator.getGroupRecordsList(args);
        } else {  // 观察项组s
            groupRecordsList = balanceCalculator.getNonBalanceGroupRecordsList(args);
        }

        return GetPatientMonitoringRecordsResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .addAllGroupRecords(groupRecordsList)
            .addAllCustomTimePoint(recordsResult.customTimePoints)
            .build();
    }

    // 调用方已在外层事务取得患者用药锁和观察记录锁。
    public GetMonitoringRecordsResult getMonitoringRecordsWithMedicationLock(
        Long pid, String deptId, int groupType, LocalDateTime startTime, LocalDateTime endTime,
        boolean syncDeviceData, List<MonitoringGroupBetaPB> groupBetaList, String accountId
    ) {
        GetMonitoringRecordsResult result = new GetMonitoringRecordsResult();

        // 获取isBalanceGroups
        final boolean isBalanceGroups = groupType == MonEnums.GROUP_TYPE_BALANCE;
        result.isBalanceGroups = isBalanceGroups;

        // 获取 recordsQueryStartUtc 和 recordsQueryEndUtc
        Pair<LocalDateTime, LocalDateTime> queryUtcTimeRange = monitoringConfig.normalizePmrQueryTimeRange(
            groupType, deptId, startTime, endTime
        );
        LocalDateTime recordsQueryStartUtc = queryUtcTimeRange.getFirst();
        LocalDateTime recordsQueryEndUtc = queryUtcTimeRange.getSecond();
        result.recordsQueryStartUtc = recordsQueryStartUtc;
        result.recordsQueryEndUtc = recordsQueryEndUtc;
        if (isBalanceGroups) {
            result.balanceStatTimeUtcHistory = shiftUtils.getBalanceStatTimeUtcHistory(deptId);
        }

        result.groupBetaList = groupBetaList;
        return readMonitoringRecords(pid, deptId, startTime, endTime, syncDeviceData, accountId,
            result);
    }

    // 调用方已取得患者用药锁和观察记录锁，按计划的读取区间补写入量和同步设备。
    @Transactional(propagation = Propagation.MANDATORY)
    public GetMonitoringRecordsResult getBalanceRecordsWithMedicationLock(
        Long pid, String deptId, BalanceRecordsQueryPlan plan, boolean syncDeviceData,
        List<MonitoringGroupBetaPB> statsGroups, String accountId
    ) {
        GetMonitoringRecordsResult result = new GetMonitoringRecordsResult();
        result.isBalanceGroups = true;
        result.recordsQueryStartUtc = plan.readStartUtc();
        result.recordsQueryEndUtc = plan.readEndUtc();
        result.groupBetaList = statsGroups;
        return readMonitoringRecords(pid, deptId, plan.readStartUtc(), plan.readEndUtc(),
            syncDeviceData, accountId, result);
    }

    // 调用方须先读取患者分组和科室参数，再读写观察项记录，保持锁顺序。
    private GetMonitoringRecordsResult readMonitoringRecords(
        Long pid, String deptId, LocalDateTime startTime, LocalDateTime endTime,
        boolean syncDeviceData, String accountId, GetMonitoringRecordsResult result
    ) {
        LocalDateTime recordsQueryStartUtc = result.recordsQueryStartUtc;
        LocalDateTime recordsQueryEndUtc = result.recordsQueryEndUtc;
        boolean isBalanceGroups = result.isBalanceGroups;
        List<MonitoringGroupBetaPB> groupBetaList = result.groupBetaList;
        List<PatientMonitoringTimePointPB> customTimePoints = isBalanceGroups ? new ArrayList<>() : timePointRepository
            .findByPidAndTimePointBetweenAndIsDeletedFalse(pid, recordsQueryStartUtc, recordsQueryEndUtc)
            .stream()
            .sorted(Comparator.comparing(PatientMonitoringTimePoint::getTimePoint))
            .map(timePoint ->
                PatientMonitoringTimePointPB.newBuilder()
                    .setId(timePoint.getId())
                    .setTimePointIso8601(TimeUtils.toIso8601String(timePoint.getTimePoint(), ZONE_ID))
                    .build()
            )
            .toList();
        result.customTimePoints = customTimePoints;

        result.recordList = readRecordsWithMedicationIntake(
            pid, deptId, recordsQueryStartUtc, recordsQueryEndUtc, accountId);

        // 获取设备相关的观察项记录
        if (syncDeviceData) {
            Pair<StatusCode, List<PatientMonitoringRecord>> resultPair = deviceDataFetcher.fetch(
                pid, recordsQueryStartUtc, recordsQueryEndUtc, customTimePoints, groupBetaList, accountId
            );
            if (resultPair.getFirst() != StatusCode.OK) {
                log.error("Failed to fetch device data: {}", resultPair.getFirst());
                result.statusCode = resultPair.getFirst();
                return result;
            }
            List<PatientMonitoringRecord> recordsToAdd = resultPair.getSecond();
            recordRepository.saveAll(recordsToAdd);
            result.recordList.addAll(recordsToAdd);

            if (!isBalanceGroups) {
                Pair<StatusCode, List<PatientMonitoringRecord>> hourlyApproxResultPair =
                    deviceDataFetcher.fetchHourlyApproxRecords(
                        pid, startTime, endTime, groupBetaList, accountId
                    );
                if (hourlyApproxResultPair.getFirst() != StatusCode.OK) {
                    log.error("Failed to fetch hourly approx device data: {}", hourlyApproxResultPair.getFirst());
                    result.statusCode = hourlyApproxResultPair.getFirst();
                    return result;
                }
                List<PatientMonitoringRecord> hourlyApproxRecordsToAdd = hourlyApproxResultPair.getSecond();
                recordRepository.saveAll(hourlyApproxRecordsToAdd);
                result.recordList.addAll(hourlyApproxRecordsToAdd);
            }
        }

        return result;
    }

    // 调用方已取得患者用药锁和观察记录锁，按统计日的半开区间补写入量并读取记录。
    @Transactional(propagation = Propagation.MANDATORY)
    public List<PatientMonitoringRecord> getBalanceRecordsForStatsDayWithMedicationLock(
        Long pid, String deptId, StatsDayWindow day, String accountId
    ) {
        return readRecordsWithMedicationIntake(
            pid, deptId, day.balanceStartUtc(), day.balanceEndUtc(), accountId);
    }

    private List<PatientMonitoringRecord> readRecordsWithMedicationIntake(
        Long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc, String accountId
    ) {
        medMonitoringService.getPatientMedMonitoringRecords(
            pid, deptId, startUtc, endUtc, accountId);
        return recordRepository.findByPidAndEffectiveTimeRange(pid, startUtc, endUtc);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void refreshBalanceGroupRecordStats(
        long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc,
        LocalDateTime calcTimeUtc, List<StatsDayWindow> days,
        List<MonitoringGroupBetaPB> groups, String accountId
    ) {
        medMonitoringService.rebuildPatientMedMonitoringRecords(
            pid, deptId, startUtc, endUtc, calcTimeUtc, accountId);
        List<PatientMonitoringRecord> records =
            recordRepository.findByPidAndEffectiveTimeRange(pid, startUtc, endUtc);
        BalanceCalculator.GetGroupRecordsListArgs args =
            BalanceCalculator.GetGroupRecordsListArgs.builder()
                .pid(pid).deptId(deptId).startTime(startUtc).endTime(endUtc)
                .groupBetaList(groups).recordList(records).modifiedBy(accountId)
                .build();
        balanceCalculator.rebuildGroupRecordsStats(args, days);
    }

    public AddPatientMonitoringRecordResp addPatientMonitoringRecord(String addPatientMonitoringRecordReqJson) {
        final AddPatientMonitoringRecordReq req;
        try {
            req = ProtoUtils.parseJsonToProto(addPatientMonitoringRecordReqJson, AddPatientMonitoringRecordReq.newBuilder());
        } catch (Exception e) {
            log.error("Failed to parse JSON: {}", e.getMessage());
            return AddPatientMonitoringRecordResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                    .build();
        }

        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("Account ID is empty.");
            return AddPatientMonitoringRecordResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                    .build();
        }

        // Fetch ValueMetaPB from monitoring_params or dept_monitoring_params
        String paramCode = req.getParamCode();
        String deptId = req.getDeptId();
        Optional<ValueMetaPB> valueMetaOpt = fetchValueMeta(deptId, paramCode);

        if (valueMetaOpt.isEmpty()) {
            log.error("ValueMetaPB not found for param_code: {}, dept_id: {}", paramCode, deptId);
            return AddPatientMonitoringRecordResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.VALUE_META_NOT_FOUND))
                    .build();
        }

        ValueMetaPB valueMeta = valueMetaOpt.get();

        // 根据科室设置决定是否按观察项配置的小数位数保存。
        GenericValuePB value = req.getValue();
        List<GenericValuePB> values = req.getValuesList();
        if (!settingService.getDeptMonitoringSettings(deptId).getKeepInputPrecision()) {
            value = ValueMetaUtils.formatParamValue(value, valueMeta);
            values = values.stream()
                .map(v -> ValueMetaUtils.formatParamValue(v, valueMeta))
                .toList();
        }

        // Ensure the value matches ValueMetaPB.value_type
        String paramValueStr;
        try {
            paramValueStr = ValueMetaUtils.extractAndFormatParamValue(value, values, valueMeta);
        } catch (IllegalArgumentException e) {
            log.error("Invalid value for param_code: {}, error: {}", paramCode, e.getMessage());
            return AddPatientMonitoringRecordResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.INVALID_PARAM_VALUE))
                    .build();
        }

        // Check for existing record
        LocalDateTime effectiveTime = TimeUtils.fromIso8601String(req.getRecordedAtIso8601(), "UTC");
        if (effectiveTime == null) {
            log.error("Invalid effective time: {}", req.getRecordedAtIso8601());
            return AddPatientMonitoringRecordResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.INVALID_TIME_FORMAT))
                    .build();
        }
        long pid = req.getPid();
        if (pid <= 0) {
            return AddPatientMonitoringRecordResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND)).build();
        }
        PatientMonitoringRecord record = PatientMonitoringRecord.builder()
            .pid(pid)
            .deptId(deptId)
            .monitoringParamCode(paramCode)
            .effectiveTime(effectiveTime)
            .paramValue(ProtoUtils.encodeMonitoringValue(
                MonitoringValuePB.newBuilder().setValue(value).addAllValues(values).build()))
            .paramValueStr(paramValueStr)
            .unit(valueMeta.getUnit())
            .deviceId(null)
            .source("")
            .note("")
            .status("")
            .modifiedBy(account.autoAcctId())
            .build();
        return lockExecutor.execute(
            List.of(LockKeys.patientMonitoringRecord(pid), LockKeys.patientNursingReport(pid)),
            () -> addPatientMonitoringRecord(record));
    }

    private AddPatientMonitoringRecordResp addPatientMonitoringRecord(
        PatientMonitoringRecord record
    ) {
        Long pid = record.getPid();
        LocalDateTime effectiveTime = record.getEffectiveTime();
        PatientRecord patientRecord = patientReader.findById(pid).orElse(null);
        if (patientRecord == null) {
            log.error("Patient not found.");
            return AddPatientMonitoringRecordResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }
        StatusCode statusCode = patientReader.validateTime(patientRecord, effectiveTime);
        if (statusCode != StatusCode.OK) {
            log.warn("Effective time is out of range.");
            return AddPatientMonitoringRecordResp.newBuilder()
                    .setRt(protoService.getReturnCode(statusCode))
                    .build();
        }

        PatientMonitoringRecord existingRecord = recordRepository
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, record.getMonitoringParamCode(), effectiveTime
            ).orElse(null);
        if (existingRecord != null) {
            log.error("Record already exists for PID: {}, effective_time: {}", pid, effectiveTime);
            return AddPatientMonitoringRecordResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.PATIENT_MONITORING_RECORD_ALREADY_EXISTS))
                    .build();
        }

        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        record.setModifiedAt(nowUtc);
        PatientMonitoringRecord newRecord = monitoringRecordUtils.saveRecordJdbc(record);
        if (newRecord == null) {
            log.error("Failed to save new monitoring record for PID: {}", pid);
            return AddPatientMonitoringRecordResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.INTERNAL_EXCEPTION))
                    .build();
        }
        // 更新护理单的处理时间（为 打印从首页到尾页都一致的护理单 提效，省二院）
        pnrUtils.updateLatestDataTime(
            pid, record.getDeptId(), effectiveTime, effectiveTime, nowUtc);

        log.info("Successfully added new record for PID: {}, effective_time: {}, by user: {}",
            pid, effectiveTime, record.getModifiedBy());
        return AddPatientMonitoringRecordResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.OK))
                .setId(newRecord.getId())
                .build();
    }

    public GenericResp updatePatientMonitoringRecord(String updatePatientMonitoringRecordReqJson) {
        final UpdatePatientMonitoringRecordReq req;
        try {
            req = ProtoUtils.parseJsonToProto(updatePatientMonitoringRecordReqJson, UpdatePatientMonitoringRecordReq.newBuilder());
        } catch (Exception e) {
            log.error("Failed to parse JSON: {}", e.getMessage());
            return GenericResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                    .build();
        }

        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("Account ID is empty.");
            return GenericResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                    .build();
        }

        return executeWithMonitoringRecordLocks(req.getId(),
            () -> updatePatientMonitoringRecord(req, account),
            StatusCode.PATIENT_MONITORING_RECORD_NOT_EXIST);
    }

    private GenericResp updatePatientMonitoringRecord(
        UpdatePatientMonitoringRecordReq req, CurrentAccount account
    ) {
        // 取得患者锁后读取最新的观察记录。
        PatientMonitoringRecord existingRecord = recordRepository
            .findByIdAndIsDeletedFalse(req.getId()).orElse(null);
        if (existingRecord == null) {
            log.error("Monitoring record not found for ID: {}", req.getId());
            return GenericResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.PATIENT_MONITORING_RECORD_NOT_EXIST))
                    .build();
        }

        // Fetch ValueMetaPB
        Long pid = existingRecord.getPid();
        String paramCode = existingRecord.getMonitoringParamCode();
        LocalDateTime effectiveTime = existingRecord.getEffectiveTime();
        String deptId = existingRecord.getDeptId();
        Optional<ValueMetaPB> valueMetaOpt = fetchValueMeta(deptId, paramCode);

        if (valueMetaOpt.isEmpty()) {
            log.error("ValueMetaPB not found for param_code: {}, dept_id: {}", paramCode, deptId);
            return GenericResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.VALUE_META_NOT_FOUND))
                    .build();
        }

        ValueMetaPB valueMeta = valueMetaOpt.get();

        // Validate and format the new value
        String paramValueStr;
        try {
            paramValueStr = ValueMetaUtils.extractAndFormatParamValue(
                req.getValue(), req.getValuesList(), valueMeta);
        } catch (IllegalArgumentException e) {
            log.error("Invalid value for param_code: {}, error: {}", paramCode, e.getMessage());
            return GenericResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.INVALID_PARAM_VALUE))
                    .build();
        }

        // 根据科室设置决定是否按观察项配置的小数位数保存。
        GenericValuePB value = req.getValue();
        List<GenericValuePB> values = req.getValuesList();
        if (!settingService.getDeptMonitoringSettings(deptId).getKeepInputPrecision()) {
            value = ValueMetaUtils.formatParamValue(value, valueMeta);
            values = values.stream()
                .map(v -> ValueMetaUtils.formatParamValue(v, valueMeta))
                .toList();
        }
        String monitoringValueStr = ProtoUtils.encodeMonitoringValue(
            MonitoringValuePB.newBuilder()
                .setValue(value)
                .addAllValues(values)
                .build()
        );

        // Update the record
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        PatientMonitoringRecord newRecord = existingRecord.toBuilder()
            .id(null)
            .paramValue(monitoringValueStr)
            .paramValueStr(paramValueStr)
            .unit(valueMeta.getUnit())
            .modifiedBy(account.autoAcctId())
            .modifiedAt(nowUtc)
            .build();
        monitoringRecordUtils.saveRecordJdbc(newRecord);

        // 更新护理单的处理时间（为 打印从首页到尾页都一致的护理单 提效，省二院）
        pnrUtils.updateLatestDataTime(pid, deptId, effectiveTime, effectiveTime, nowUtc);

        log.info("Successfully updated monitoring record for ID: {}, by user: {}",
            req.getId(), account.autoAcctId());
        return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.OK))
                .build();
    }

    public GenericResp deletePatientMonitoringRecord(String deletePatientMonitoringRecordReqJson) {
        // Parse JSON to Proto
        final DeletePatientMonitoringRecordReq req;
        try {
            req = ProtoUtils.parseJsonToProto(deletePatientMonitoringRecordReqJson, DeletePatientMonitoringRecordReq.newBuilder());
        } catch (Exception e) {
            log.error("Failed to parse JSON: {}", e.getMessage());
            return GenericResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                    .build();
        }

        // Get the current account ID
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("Account ID is empty.");
            return GenericResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                    .build();
        }

        long recordId = req.getId();
        return executeWithMonitoringRecordLocks(recordId,
            () -> deletePatientMonitoringRecord(recordId, account.autoAcctId()), StatusCode.OK);
    }

    private GenericResp deletePatientMonitoringRecord(long recordId, String accountId) {
        PatientMonitoringRecord deletedRecord = monitoringRecordUtils.deleteRecord(recordId,
            accountId);
        if (deletedRecord != null) {
            log.info("Deleted PatientMonitoringRecord ID: {}. User: {}",
                recordId, accountId);
            // 更新护理单的处理时间（为 打印从首页到尾页都一致的护理单 提效，省二院）
            Long pid = deletedRecord.getPid();
            String deptId = deletedRecord.getDeptId();
            LocalDateTime effectiveTime = deletedRecord.getEffectiveTime();
            LocalDateTime nowUtc = TimeUtils.getNowUtc();
            pnrUtils.updateLatestDataTime(pid, deptId, effectiveTime, effectiveTime, nowUtc);
        }

        return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.OK))
                .build();
    }

    public AddPatientMonitoringTimePointsResp addPatientMonitoringTimePoints(String addPatientMonitoringTimePointsReqJson) {
        // Parse request
        AddPatientMonitoringTimePointsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(addPatientMonitoringTimePointsReqJson, AddPatientMonitoringTimePointsReq.newBuilder());
        } catch (Exception e) {
            log.error("Failed to parse JSON: {}", e.getMessage());
            return AddPatientMonitoringTimePointsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // Get accountId
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("AccountId is empty.");
            return AddPatientMonitoringTimePointsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        long pid = req.getPid();
        if (pid <= 0) {
            return AddPatientMonitoringTimePointsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND)).build();
        }
        return lockExecutor.execute(List.of(LockKeys.patientMonitoringRecord(pid)),
            () -> addPatientMonitoringTimePoints(req, account.autoAcctId()));
    }

    private AddPatientMonitoringTimePointsResp addPatientMonitoringTimePoints(
        AddPatientMonitoringTimePointsReq req, String accountId
    ) {
        long pid = req.getPid();
        PatientRecord patientRecord = patientReader.findById(pid).orElse(null);
        if (patientRecord == null) {
            log.error("Patient not found.");
            return AddPatientMonitoringTimePointsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }

        if (req.getTimePointIso8601Count() <= 0) {
            log.error("No valid time points provided for PID: {} by User: {}",
                pid, accountId);
            return AddPatientMonitoringTimePointsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.MONITORING_TIME_POINTS_EMPTY))
                .build();
        }

        // Convert and deduplicate time points
        List<LocalDateTime> timePointList = req.getTimePointIso8601List().stream()
            .map(tp -> TimeUtils.fromIso8601String(tp, "UTC"))
            .toList();
        Set<LocalDateTime> timePointSet = timePointList.stream().filter(Objects::nonNull)
            .collect(Collectors.toSet());

        // 检查日期的合法性
        for (LocalDateTime timePoint : timePointSet) {
            StatusCode statusCode = patientReader.validateTime(patientRecord, timePoint);
            if (statusCode != StatusCode.OK) {
                log.warn("Effective time is out of range.");
                return AddPatientMonitoringTimePointsResp.newBuilder()
                        .setRt(protoService.getReturnCode(statusCode))
                        .build();
            }
        }

        // Query the database to check existence of each time point
        List<PatientMonitoringTimePoint> existingTimePoints = timePointRepository
            .findByPidAndTimePointInAndIsDeletedFalse(pid, timePointSet);
        Map<LocalDateTime, Long> existingTimePointMap = existingTimePoints.stream()
            .collect(Collectors.toMap(
                PatientMonitoringTimePoint::getTimePoint,
                PatientMonitoringTimePoint::getId,
                (existing, replacement) -> existing, // 处理键冲突的合并函数
                HashMap::new // 指定结果类型为 HashMap
            ));

        // Insert new time points
        List<LocalDateTime> newTimePoints = new ArrayList<>();
        List<LocalDateTime> dupTimePoints = new ArrayList<>();
        for (LocalDateTime timePoint : timePointList) {
            if (existingTimePointMap.containsKey(timePoint)) {
                dupTimePoints.add(timePoint);
                continue;
            }
            newTimePoints.add(timePoint);
        }

        for (LocalDateTime timePoint : newTimePoints) {
            PatientMonitoringTimePoint newTimePoint = PatientMonitoringTimePoint.builder()
                .pid(pid)
                .deptId(req.getDeptId())
                .timePoint(timePoint)
                .modifiedBy(accountId)
                .modifiedAt(TimeUtils.getNowUtc())
                .isDeleted(false)
                .build();
            newTimePoint = timePointRepository.save(newTimePoint);
            existingTimePointMap.put(timePoint, newTimePoint.getId());
            log.info("Added TimePoint: {} for PID: {} by User: {}, newID {}",
                timePoint, pid, accountId, newTimePoint.getId());
        }

        List<Long> insertedIds = timePointList.stream()
            .map(timePoint -> existingTimePointMap.getOrDefault(timePoint, -1L))
            .toList();

        return AddPatientMonitoringTimePointsResp.newBuilder()
            .setRt(protoService.getReturnCode(
                dupTimePoints.isEmpty() ? StatusCode.OK : StatusCode.MONITORING_TIME_POINTS_DUPLICATE
            ))
            .addAllId(insertedIds)
            .build();
    }

    public GenericResp deletePatientMonitoringTimePoints(String deletePatientMonitoringTimePointsReqJson) {
        // Parse request
        DeletePatientMonitoringTimePointsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(deletePatientMonitoringTimePointsReqJson, DeletePatientMonitoringTimePointsReq.newBuilder());
        } catch (Exception e) {
            log.error("Failed to parse JSON: {}", e.getMessage());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // Get accountId
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("AccountId is empty.");
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        long timePointId = req.getId();
        Supplier<Long> findPatientId = () ->
            PatientMonitoringTimePointJdbc.findActivePatientIdById(jdbcTemplate, timePointId);
        return lockExecutor.executePlannedIfPresent(findPatientId,
            pid -> List.of(LockKeys.patientMonitoringRecord(pid),
                LockKeys.patientNursingReport(pid)),
            pid -> Objects.equals(pid, findPatientId.get()),
            pid -> deletePatientMonitoringTimePoints(timePointId, account.autoAcctId()),
            ReturnCodeUtils.genericResponse(protoService.getReturnCode(StatusCode.OK)));
    }

    private GenericResp deletePatientMonitoringTimePoints(long timePointId, String accountId) {
        Optional<PatientMonitoringTimePoint> optionalTimePoint =
            timePointRepository.findById(timePointId);
        if (optionalTimePoint.isEmpty() || optionalTimePoint.get().getIsDeleted()) {
            log.info("TimePoint ID {} not found or already deleted. User: {}",
                timePointId, accountId);
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.OK)) // Deletion is idempotent
                .build();
        }

        // Mark as deleted
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        PatientMonitoringTimePoint timePoint = optionalTimePoint.get();
        timePoint.setIsDeleted(true);
        timePoint.setDeletedBy(accountId);
        timePoint.setDeletedAt(nowUtc);

        timePointRepository.save(timePoint);

        // 删除时间点相关的数据，保存到历史表
        List<PatientMonitoringRecord> recordsToDelete = recordRepository
            .findByPidAndEffectiveTimeAndIsDeletedFalse(timePoint.getPid(), timePoint.getTimePoint());
        Set<String> affectedDeptIds = new HashSet<>();
        for (PatientMonitoringRecord record : recordsToDelete) {
            affectedDeptIds.add(record.getDeptId());
            monitoringRecordUtils.markRecordAsDeleted(record, accountId, nowUtc);
            log.info("Deleted PatientMonitoringRecord ID: {} by User: {}",
                record.getId(), accountId);
        }
        recordRepository.saveAll(recordsToDelete);

        // AH2 普通观察项查询延伸至统计日结束后的首分钟。
        LocalDateTime time = timePoint.getTimePoint();
        for (String deptId : affectedDeptIds) {
            pnrUtils.updateLatestDataTime(timePoint.getPid(), deptId, time.minusMinutes(1), time,
                nowUtc);
        }

        log.info("Deleted PatientMonitoringTimePoint ID: {} by User: {}", timePointId, accountId);
        return GenericResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .build();
    }

    private GenericResp executeWithMonitoringRecordLocks(
        long recordId, Supplier<GenericResp> action, StatusCode missingStatus
    ) {
        Supplier<Long> findPatientId = () ->
            PatientMonitoringRecordJdbc.findActivePatientIdById(jdbcTemplate, recordId);
        return lockExecutor.executePlannedIfPresent(findPatientId,
            pid -> List.of(LockKeys.patientMonitoringRecord(pid), LockKeys.patientNursingReport(pid)),
            pid -> Objects.equals(pid, findPatientId.get()),
            pid -> action.get(), ReturnCodeUtils.genericResponse(
                protoService.getReturnCode(missingStatus)));
    }

    // apacheII 评分模块中调用
    @Transactional
    public Pair<ValueMetaPB, List<TimedGenericValuePB>> fetchMonitoringItem(
        Long pid, String deptId, String monitoringCode, LocalDateTime queryStartUtc, LocalDateTime queryEndUtc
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
                .setRecordedAtIso8601(TimeUtils.toIso8601String(record.getEffectiveTime(), ZONE_ID))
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

    @Transactional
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

            DailyBalanceStats dailyStats = dailyStatsMap.computeIfAbsent(date, d -> new DailyBalanceStats());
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

            DailyBalanceStats dailyStats = dailyStatsMap.computeIfAbsent(date, d -> new DailyBalanceStats());
            dailyStats.output = outputMl;
        }

        // 获取目标平衡量统计
        List<PatientTargetDailyBalance> targetDailyBalanceList = targetDailyBalanceRepo
            .findByPidAndShiftStartTimeBetweenAndIsDeletedFalse(
                pid, queryStartMidnightUtc, queryEndMidnightUtc.plusMinutes(1)
            );
        for (PatientTargetDailyBalance target : targetDailyBalanceList) {
            LocalDateTime date = target.getShiftStartTime();
            DailyBalanceStats dailyStats = dailyStatsMap.computeIfAbsent(date, d -> new DailyBalanceStats());
            dailyStats.targetBalance = target.getTargetBalanceMl() == null ?
                0f : target.getTargetBalanceMl().floatValue();
        }

        List<DailyBalancePB> dailyBalanceList = new ArrayList<>();
        for (Map.Entry<LocalDateTime, DailyBalanceStats> entry : dailyStatsMap.entrySet()) {
            LocalDateTime date = entry.getKey();
            DailyBalanceStats stats = entry.getValue();
            float balance = stats.intake - stats.output;

            DailyBalancePB dailyPb = DailyBalancePB.newBuilder()
                .setDateIso8601(TimeUtils.toIso8601String(date, ZONE_ID))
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

    private Optional<ValueMetaPB> fetchValueMeta(String deptId, String paramCode) {
        return Optional.ofNullable(deptMonMetaReader.getMonitoringParams(deptId).get(paramCode))
            .map(MonitoringParamPB::getValueMeta);
    }

    private List<LocalDateTime> getBalanceStatsDates(
        ShiftSettingsPB shiftSettings,
        List<Pair<LocalDateTime, Integer>> balanceDailyShiftHours,
        LocalDateTime effectiveTimeUtc
    ) {
        List<LocalDateTime> balanceLocalMidnightUtcList = new ArrayList<>();

        for (Pair<LocalDateTime, Integer> shift : balanceDailyShiftHours) {
            LocalDateTime shiftStartUtc = shift.getFirst();
            int shiftStartHour = shift.getSecond();
            // if ((shiftStartUtc + shiftStartHour) <= effectiveTimeUtc &&
            //     effectiveTimeUtc < (shiftStartUtc + shiftStartHour + 24 hours))
            // )
            if (!shiftStartUtc.plusHours(shiftStartHour).isAfter(effectiveTimeUtc) && 
                effectiveTimeUtc.isBefore(shiftStartUtc.plusDays(1).plusHours(shiftStartHour))
            ) {
                balanceLocalMidnightUtcList.add(shiftStartUtc);
            }

            // if ((effectiveTimeUtc - shiftStartUtc) >= 48h) break;
            if (shiftStartUtc.plusDays(2).isBefore(effectiveTimeUtc)) {
                break;
            }
        }

        if (balanceLocalMidnightUtcList.isEmpty()) {
            LocalDateTime defaultMidnightUtc = ShiftDayResolver.getShiftDayLocalMidnightAsUtc(
                shiftSettings, effectiveTimeUtc, ZONE_ID
            );
            balanceLocalMidnightUtcList.add(defaultMidnightUtc);
        }
        return balanceLocalMidnightUtcList;
    }

    private String getValueStr(float value, ValueMetaPB valueMeta) {
        if (valueMeta == null) return "";
        GenericValuePB genericValue = ValueMetaUtils.convertFloatTo(value, valueMeta);
        return ValueMetaUtils.extractAndFormatParamValue(genericValue, valueMeta) + valueMeta.getUnit();
    }

    public record PreparedMonitoringRecordsQuery(
        long pid,
        String deptId,
        int groupType,
        LocalDateTime startTime,
        LocalDateTime endTime,
        boolean syncDeviceData,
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

    private final String ZONE_ID;

    private final ConfigProtoService protoService;
    private final ConfigShiftUtils shiftUtils;
    private final UserQuery userQuery;
    private final PatientReader patientReader;
    private final PatientDrainageReader patientDrainageReader;
    private final BalanceDisplayRangeResolver balanceDisplayRangeResolver;
    private final StatsDayWindowResolver statsDayWindowResolver;
    private final MedicationIntakeService medMonitoringService;
    private final MonitoringConfig monitoringConfig;
    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientMonMetaService patientMonMetaService;
    private final SettingService settingService;
    private final BalanceCalculator balanceCalculator;
    private final DeviceDataFetcher deviceDataFetcher;
    private final MonitoringRecordUtils monitoringRecordUtils;
    private final PatientNursingReportInvalidationService pnrUtils;

    private final PatientMonitoringRecordRepository recordRepository;
    private final PatientTargetDailyBalanceRepository targetDailyBalanceRepo;
    private final PatientMonitoringTimePointRepository timePointRepository;
    private final PatientMonitoringRecordStatsDailyRepository dailyStatsRepository;
    private final LockExecutor lockExecutor;
    private final JdbcTemplate jdbcTemplate;
}
