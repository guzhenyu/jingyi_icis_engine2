package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordPreparer;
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
        if (groupsResp.getRt().getCode() != StatusCode.OK.ordinal()) {
            return new MonitoringReportResult(groupsResp.getRt(), 0);
        }

        Pair<StatusCode, PatientMonitoringService.PreparedMonitoringRecordsQuery> prepared =
            patientMonitoringService.prepareMonitoringRecordsQuery(recordsReq);
        if (prepared.getFirst() != StatusCode.OK) {
            ReturnCode rt = ReturnCodeUtils.getReturnCode(statusCodeMsgs, prepared.getFirst());
            return new MonitoringReportResult(rt, 0);
        }

        return buildReportWithLocks(request, groupsResp, prepared.getSecond(), null);
    }

    private GetPatientMonitoringRecordsReq recordsRequest(MonitoringReportRequest request) {
        return GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(request.getPid())
            .setDeptId(request.getDeptId())
            .setGroupType(request.getGroupType())
            .setQueryStartIso8601(TimeUtils.toIso8601StringWithNanos(
                request.getQueryStartUtc(), "UTC"))
            .setQueryEndIso8601(TimeUtils.toIso8601StringWithNanos(
                request.getQueryEndUtc(), "UTC"))
            .setPreparation(MonitoringRecordPreparer.MEDICATION_ONLY)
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

        Pair<StatusCode, PatientMonitoringService.PreparedMonitoringRecordsQuery> prepared =
            patientMonitoringService.prepareBalanceRecordsForStatsDay(recordsRequest(request), day);
        if (prepared.getFirst() != StatusCode.OK) return error(prepared.getFirst());

        PatientMonitoringService.PreparedMonitoringRecordsQuery query = prepared.getSecond();
        GetPatientMonitoringGroupsResp groupsResp = GetPatientMonitoringGroupsResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK))
            .addAllMonitoringGroup(query.statsGroups()).build();
        return buildReportWithLocks(request, groupsResp, query, day);
    }

    private MonitoringReportResult buildReportWithLocks(
        MonitoringReportRequest request, GetPatientMonitoringGroupsResp groupsResp,
        PatientMonitoringService.PreparedMonitoringRecordsQuery query, StatsDayWindow balanceDay
    ) {
        long patientId = query.pid();
        List<String> lockKeys = new ArrayList<>(List.of(
            LockKeys.medicationOrderGroup(patientId), LockKeys.patientMonitoringRecord(patientId)));
        if (query.groupType() == MonEnums.GROUP_TYPE_BALANCE) {
            lockKeys.add(LockKeys.patientNursingReport(patientId));
        }
        try {
            return lockExecutor.execute(lockKeys,
                () -> buildReport(request, groupsResp, query, balanceDay));
        } catch (MonitoringRecordPreparer.PreparationFailure e) {
            return error(e.status());
        }
    }

    private MonitoringReportResult buildReport(
        MonitoringReportRequest request, GetPatientMonitoringGroupsResp groupsResp,
        PatientMonitoringService.PreparedMonitoringRecordsQuery query, StatsDayWindow balanceDay
    ) {
        GetPatientMonitoringRecordsResp recordsResp =
            patientMonitoringService.collectMonitoringRecordsWithMedicationLock(query);
        if (recordsResp.getRt().getCode() != StatusCode.OK.ordinal()) {
            return new MonitoringReportResult(recordsResp.getRt(), 0);
        }

        Pair<StatusCode, Integer> reportStatus = balanceDay == null
            ? monitoringReportService.generateMonitoringReport(request.getReportPath(),
                request.getShiftStartTime(), request.isBalanceReport(), request.getPatientRecord(),
                groupsResp, recordsResp)
            : monitoringReportService.generateBalanceReport(request.getReportPath(), balanceDay,
                request.getPatientRecord(), groupsResp, recordsResp);
        if (reportStatus.getFirst() != StatusCode.OK) {
            return error(reportStatus.getFirst());
        }

        ReturnCode returnCode = ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK);
        return new MonitoringReportResult(returnCode, reportStatus.getSecond());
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
