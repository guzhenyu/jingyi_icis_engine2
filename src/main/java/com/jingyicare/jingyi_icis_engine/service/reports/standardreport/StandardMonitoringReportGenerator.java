package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientService;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportGenerator;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportResult;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
public class StandardMonitoringReportGenerator implements MonitoringReportGenerator {
    public StandardMonitoringReportGenerator(
        @Autowired ConfigProtoService protoService,
        @Autowired PatientMonMetaService patientMonMetaService,
        @Autowired PatientMonitoringService patientMonitoringService,
        @Autowired MonitoringReportService monitoringReportService,
        StatsDayWindowResolver statsDayWindowResolver,
        PatientService patientService,
        LockExecutor lockExecutor
    ) {
        this.statusCodeMsgs = protoService.getConfig().getText().getStatusCodeMsgList();
        this.zoneId = protoService.getConfig().getZoneId();
        this.patientMonMetaService = patientMonMetaService;
        this.patientMonitoringService = patientMonitoringService;
        this.monitoringReportService = monitoringReportService;
        this.statsDayWindowResolver = statsDayWindowResolver;
        this.patientService = patientService;
        this.lockExecutor = lockExecutor;
    }

    @Override
    public String version() {
        return "standard";
    }

    @Override
    public MonitoringReportResult generate(MonitoringReportRequest request) {
        if (request.isBalanceReport()) return generateBalanceReport(request);

        GetPatientMonitoringRecordsReq recordsReq = recordsRequest(request);
        GetPatientMonitoringGroupsReq groupsReq = GetPatientMonitoringGroupsReq.newBuilder()
            .setPid(recordsReq.getPid())
            .setDeptId(recordsReq.getDeptId())
            .setGroupType(recordsReq.getGroupType())
            .setQueryStartIso8601(recordsReq.getQueryStartIso8601())
            .setQueryEndIso8601(recordsReq.getQueryEndIso8601())
            .build();
        GetPatientMonitoringGroupsResp groupsResp =
            patientMonMetaService.getPatientMonitoringGroupsForNursingReport(groupsReq);
        if (groupsResp.getRt().getCode() != StatusCode.OK_VALUE) {
            return new MonitoringReportResult(groupsResp.getRt(), 0);
        }

        Pair<StatusCode, ObservationQuery> prepared =
            patientMonitoringService.prepareObservationQuery(recordsReq);
        if (prepared.getFirst() != StatusCode.OK) return error(prepared.getFirst());

        // 观察单的表头布局和读数分组分别装配，均在记录事务前完成。
        ObservationQuery query = prepared.getSecond();
        List<MonitoringGroupBetaPB> recordGroups =
            patientMonitoringService.loadObservationGroups(query, recordsReq.getGroupType());
        return buildReportWithLocks(PatientMonitoringService.recordLockKeys(query),
            () -> patientMonitoringService.collectObservationInTransaction(query, recordGroups),
            records -> monitoringReportService.generateMonitoringReport(
                request.getReportPath(), request.getShiftStartTime(), false,
                request.getPatientRecord(), groupsResp, records));
    }

    private GetPatientMonitoringRecordsReq recordsRequest(MonitoringReportRequest request) {
        MonitoringRecordPreparationPB preparation = request.isBalanceReport()
            ? RecordQueryContext.MEDICATION_ONLY
            : MonitoringRecordPreparationPB.getDefaultInstance();
        return GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(request.getPid())
            .setDeptId(request.getDeptId())
            .setGroupType(request.getGroupType())
            .setQueryStartIso8601(TimeUtils.toIso8601StringWithNanos(
                request.getQueryStartUtc(), "UTC"))
            .setQueryEndIso8601(TimeUtils.toIso8601StringWithNanos(
                request.getQueryEndUtc(), "UTC"))
            .setPreparation(preparation)
            .build();
    }

    private MonitoringReportResult generateBalanceReport(MonitoringReportRequest request) {
        if (request.getPatientRecord() == null) return error(StatusCode.PATIENT_NOT_FOUND);
        String deptId = request.getDeptId();
        if (!Objects.equals(request.getPatientRecord().getDeptId(), deptId)) {
            return error(StatusCode.PATIENT_DEPT_MISMATCH);
        }
        if (request.getQueryStartUtc() == null) return error(StatusCode.INVALID_TIME_FORMAT);

        LocalDate date = TimeUtils.getLocalDateTimeFromUtc(request.getQueryStartUtc(), zoneId)
            .toLocalDate();
        StatsDayWindow day;
        try {
            day = statsDayWindowResolver.resolveByDate(date, deptId);
        } catch (IllegalArgumentException e) {
            return new MonitoringReportResult(ReturnCodeUtils.getReturnCode(
                statusCodeMsgs, StatusCode.INVALID_PARAM_VALUE, e.getMessage()), 0);
        }
        if (!day.balanceStartUtc().isBefore(day.balanceEndUtc())) {
            return error(StatusCode.INVALID_SHIFT_TIME);
        }
        StatusCode timeRange = patientService.validateTimeRange(request.getPatientRecord(),
            day.balanceStartUtc(), day.balanceEndUtc().minusNanos(1));
        if (timeRange != StatusCode.OK) return error(timeRange);

        Pair<StatusCode, BalanceQuery> prepared =
            patientMonitoringService.prepareBalanceQueryForStatsDay(recordsRequest(request), day);
        if (prepared.getFirst() != StatusCode.OK) return error(prepared.getFirst());

        // 平衡单按同一个统计日装配表头、写回汇总和渲染明细。
        BalanceQuery query = prepared.getSecond();
        PatientMonMetaService.BalanceGroups groups =
            patientMonitoringService.loadStatsBalanceGroups(query);
        GetPatientMonitoringGroupsResp groupsResp = GetPatientMonitoringGroupsResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK))
            .addAllMonitoringGroup(groups.displayGroups()).build();
        return buildReportWithLocks(PatientMonitoringService.recordLockKeys(query),
            () -> patientMonitoringService.collectBalanceRecordsInTransaction(query, groups),
            records -> monitoringReportService.generateBalanceReport(request.getReportPath(), day,
                request.getPatientRecord(), groupsResp, records));
    }

    private MonitoringReportResult buildReportWithLocks(
        List<String> keys, Supplier<GetPatientMonitoringRecordsResp> collectRecords,
        Function<GetPatientMonitoringRecordsResp, Pair<StatusCode, Integer>> render
    ) {
        return lockExecutor.execute(keys, () -> {
            GetPatientMonitoringRecordsResp records = collectRecords.get();
            if (records.getRt().getCode() != StatusCode.OK_VALUE) {
                return new MonitoringReportResult(records.getRt(), 0);
            }
            Pair<StatusCode, Integer> result = render.apply(records);
            if (result.getFirst() != StatusCode.OK) return error(result.getFirst());
            return new MonitoringReportResult(
                ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK),
                result.getSecond());
        });
    }

    private MonitoringReportResult error(StatusCode statusCode) {
        return new MonitoringReportResult(
            ReturnCodeUtils.getReturnCode(statusCodeMsgs, statusCode), 0);
    }

    private final List<String> statusCodeMsgs;
    private final String zoneId;
    private final PatientMonMetaService patientMonMetaService;
    private final PatientMonitoringService patientMonitoringService;
    private final MonitoringReportService monitoringReportService;
    private final StatsDayWindowResolver statsDayWindowResolver;
    private final PatientService patientService;
    private final LockExecutor lockExecutor;
}
