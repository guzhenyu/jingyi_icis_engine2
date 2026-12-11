package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportGenerator;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportResult;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

@Service
public class StandardMonitoringReportGenerator implements MonitoringReportGenerator {
    public StandardMonitoringReportGenerator(
        @Autowired ConfigProtoService protoService,
        @Autowired PatientMonMetaService patientMonMetaService,
        @Autowired PatientMonitoringService patientMonitoringService,
        @Autowired MonitoringReportService monitoringReportService,
        LockExecutor lockExecutor
    ) {
        this.statusCodeMsgs = protoService.getConfig().getText().getStatusCodeMsgList();
        this.patientMonMetaService = patientMonMetaService;
        this.patientMonitoringService = patientMonitoringService;
        this.monitoringReportService = monitoringReportService;
        this.lockExecutor = lockExecutor;
    }

    @Override
    public String version() {
        return "standard";
    }

    @Override
    public MonitoringReportResult generate(MonitoringReportRequest request) {
        GetPatientMonitoringGroupsResp groupsResp =
            patientMonMetaService
                .getPatientMonitoringGroupsForNursingReport(request.getRawRequestJson());
        if (groupsResp.getRt().getCode() != StatusCode.OK.ordinal()) {
            return new MonitoringReportResult(groupsResp.getRt(), 0);
        }

        Pair<StatusCode, PatientMonitoringService.PreparedMonitoringRecordsQuery> prepared =
            patientMonitoringService.prepareMonitoringRecordsQuery(request.getRawRequestJson());
        if (prepared.getFirst() != StatusCode.OK) {
            ReturnCode rt = ReturnCodeUtils.getReturnCode(statusCodeMsgs, prepared.getFirst());
            return new MonitoringReportResult(rt, 0);
        }

        PatientMonitoringService.PreparedMonitoringRecordsQuery query = prepared.getSecond();
        long patientId = query.pid();
        List<String> lockKeys = new ArrayList<>(List.of(
            LockKeys.medicationOrderGroup(patientId), LockKeys.patientMonitoringRecord(patientId)));
        if (query.groupType() == MonEnums.GROUP_TYPE_BALANCE) {
            lockKeys.add(LockKeys.patientNursingReport(patientId));
        }
        return lockExecutor.execute(lockKeys, () -> buildReport(request, groupsResp, query));
    }

    private MonitoringReportResult buildReport(
        MonitoringReportRequest request, GetPatientMonitoringGroupsResp groupsResp,
        PatientMonitoringService.PreparedMonitoringRecordsQuery query
    ) {
        GetPatientMonitoringRecordsResp recordsResp =
            patientMonitoringService.collectMonitoringRecordsWithMedicationLock(query);
        if (recordsResp.getRt().getCode() != StatusCode.OK.ordinal()) {
            return new MonitoringReportResult(recordsResp.getRt(), 0);
        }

        Pair<StatusCode, Integer> reportStatus = monitoringReportService.generateMonitoringReport(
            request.getReportPath(),
            request.getShiftStartTime(),
            request.isBalanceReport(),
            request.getPatientRecord(),
            groupsResp,
            recordsResp
        );
        if (reportStatus.getFirst() != StatusCode.OK) {
            ReturnCode returnCode = ReturnCodeUtils.getReturnCode(statusCodeMsgs, reportStatus.getFirst());
            return new MonitoringReportResult(returnCode, 0);
        }

        ReturnCode returnCode = ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK);
        return new MonitoringReportResult(returnCode, reportStatus.getSecond());
    }

    private final List<String> statusCodeMsgs;
    private final PatientMonMetaService patientMonMetaService;
    private final PatientMonitoringService patientMonitoringService;
    private final MonitoringReportService monitoringReportService;
    private final LockExecutor lockExecutor;
}
