package com.jingyicare.jingyi_icis_engine.service.monitorings;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringTimePoint;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceRecordCollector;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.*;

/** 监护记录 HTTP 入口。内部业务直接使用记录读写和统计组件。 */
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

        boolean balance = req.getGroupType() == MonEnums.GROUP_TYPE_BALANCE;
        MonitoringRecordPreparationPB preparation = req.getPreparation();
        boolean wrongSource = balance
            ? preparation.getSyncDeviceData() : preparation.getSyncMedicationIntake();
        if (!req.hasPreparation() || wrongSource) return queryError(StatusCode.INVALID_PARAM_VALUE);

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return queryError(StatusCode.ACCOUNT_NOT_FOUND);
        LocalDateTime start = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        LocalDateTime end = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        if (start == null || end == null || !start.isBefore(end)) {
            return queryError(StatusCode.INVALID_TIME_RANGE);
        }
        PatientRecord patient = patientReader.findById(req.getPid()).orElse(null);
        if (patient == null) return queryError(StatusCode.PATIENT_NOT_FOUND);
        if (!Objects.equals(patient.getDeptId(), req.getDeptId())) {
            return queryError(StatusCode.PATIENT_DEPT_MISMATCH);
        }

        RecordQueryContext context = new RecordQueryContext(
            req.getPid(), req.getDeptId(), account.autoAcctId(), preparation);
        RecordTimeRange range = new RecordTimeRange(start, end);
        return balance
            ? getBalanceRecords(context, range)
            : getObservationRecords(new ObservationQuery(context, range), req.getGroupType());
    }

    private GetPatientMonitoringRecordsResp getObservationRecords(
        ObservationQuery query, int groupType
    ) {
        RecordQueryContext context = query.context();
        List<MonitoringGroupBetaPB> groups =
            patientMonMetaService.loadObservationGroups(query, groupType);
        try {
            return lockExecutor.execute(MonitoringRecordLocks.observation(query), () -> {
                DeptMonitoringSettingsPB settings =
                    settingService.getDeptMonitoringSettings(context.deptId());
                RecordTimeRange range = query.readRange(settings);
                List<PatientMonitoringTimePoint> points =
                    observationReader.listTimePoints(context.pid(), range);
                if (context.preparation().getSyncDeviceData()) {
                    deviceCollector.collect(query, settings, groups, points.stream()
                        .map(PatientMonitoringTimePoint::getTimePoint).toList());
                }
                String zoneId = protoService.getZoneId();
                return GetPatientMonitoringRecordsResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.OK))
                    .addAllCustomTimePoint(points.stream()
                        .map(point -> MonMapper.toPatientMonitoringTimePointPB(point, zoneId))
                        .toList())
                    .addAllGroupRecords(observationReader.readGroups(context.pid(), range, groups))
                    .build();
            });
        } catch (DeviceRecordCollector.CollectionFailure e) {
            // 在事务回滚后再把采集失败转换为业务错误。
            return queryError(e.status());
        }
    }

    private GetPatientMonitoringRecordsResp getBalanceRecords(
        RecordQueryContext context, RecordTimeRange range
    ) {
        List<StatsDayWindow> days;
        try {
            days = statsDayWindowResolver.resolveBalanceWindowsOverlapping(
                context.deptId(), range.startUtc(), range.endExclusiveUtc());
        } catch (IllegalArgumentException e) {
            log.warn("出入量统计窗口配置无效，科室 {}", context.deptId(), e);
            return queryError(StatusCode.INVALID_PARAM_VALUE);
        }

        BalanceQuery query = new BalanceQuery(context, range, days);
        RecordTimeRange layoutRange = balanceDisplayRangeResolver.resolve(context.deptId(), range);
        PatientMonMetaService.BalanceGroups groups =
            patientMonMetaService.loadBalanceGroups(query, layoutRange);
        return lockExecutor.execute(MonitoringRecordLocks.balance(query), () -> {
            BalanceStats stats = balanceStats.calculateForDisplay(query, groups);
            return GetPatientMonitoringRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.OK))
                .addAllGroupRecords(balanceMapper.toGroupRecords(
                    stats, deptMonMetaReader.getMonitoringParams(context.deptId())))
                .build();
        });
    }

    private GetPatientMonitoringRecordsResp queryError(StatusCode status) {
        return GetPatientMonitoringRecordsResp.newBuilder()
            .setRt(protoService.getReturnCode(status)).build();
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

    private final ConfigProtoService protoService;
    private final UserQuery userQuery;
    private final PatientReader patientReader;
    private final BalanceDisplayRangeResolver balanceDisplayRangeResolver;
    private final StatsDayWindowResolver statsDayWindowResolver;
    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientMonMetaService patientMonMetaService;
    private final SettingService settingService;
    private final BalanceRecordMapper balanceMapper;
    private final BalanceStatsService balanceStats;
    private final DeviceRecordCollector deviceCollector;
    private final ObservationRecordReader observationReader;
    private final PatientRecordWriter writer;
    private final LockExecutor lockExecutor;
}
