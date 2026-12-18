package com.jingyicare.jingyi_icis_engine.service.reports.standardreport;

import java.time.LocalDate;
import java.util.List;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupRecordsPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.ObservationRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceRecordMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientService;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportGenerator;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportResult;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@RequiredArgsConstructor
public class StandardMonitoringReportGenerator implements MonitoringReportGenerator {
    @Override
    public String version() {
        return "standard";
    }

    @Override
    public MonitoringReportResult generate(MonitoringReportRequest request) {
        // ReportService 已取得当前账号和患者班次，此处校验报表上下文的一致性。
        if (StrUtils.isBlank(request.getAccountId())) return error(StatusCode.ACCOUNT_NOT_FOUND);
        PatientRecord patient = request.getPatientRecord();
        Long pid = request.getPid();
        if (patient == null || pid == null || !pid.equals(patient.getId())) {
            return error(StatusCode.PATIENT_NOT_FOUND);
        }
        String deptId = request.getDeptId();
        if (deptId == null || !deptId.equals(patient.getDeptId())) {
            return error(StatusCode.PATIENT_DEPT_MISMATCH);
        }
        Integer groupType = request.getGroupType();
        if (groupType == null ||
            request.isBalanceReport() != (groupType == MonEnums.GROUP_TYPE_BALANCE)) {
            return error(StatusCode.INVALID_PARAM_VALUE);
        }
        if (request.getQueryStartUtc() == null || request.getQueryEndUtc() == null) {
            return error(StatusCode.INVALID_TIME_FORMAT);
        }
        if (!request.getQueryStartUtc().isBefore(request.getQueryEndUtc())) {
            return error(StatusCode.INVALID_TIME_RANGE);
        }
        if (request.isBalanceReport()) return generateBalanceReport(request);

        // 观察单按原查询范围加首尾宽限，表头和明细共用只读布局。
        List<MonitoringGroupBetaPB> groups = patientMonMetaService.reportGroups(
            pid, deptId, groupType, List.of());
        RecordTimeRange range = new RecordTimeRange(
            request.getQueryStartUtc(), request.getQueryEndUtc())
            .withCustomTimePointGrace(settingService.getDeptMonitoringSettings(deptId));
        List<MonitoringGroupRecordsPB> records = ObservationRecordReader.toGroupRecords(
            reportReader.readObservations(pid, deptId, range), groups, config.getZoneId());
        return renderer.generateMonitoringReport(request.getReportPath(),
            request.getShiftStartTime(), patient, groups, records);
    }

    private MonitoringReportResult generateBalanceReport(MonitoringReportRequest request) {
        String deptId = request.getDeptId();
        LocalDate date = TimeUtils.getLocalDateTimeFromUtc(
            request.getQueryStartUtc(), config.getZoneId()).toLocalDate();
        StatsDayWindow day;
        try {
            day = statsDayWindowResolver.resolveByDate(date, deptId);
        } catch (IllegalArgumentException e) {
            return new MonitoringReportResult(ReturnCodeUtils.getReturnCode(
                config.getText().getStatusCodeMsgList(), StatusCode.INVALID_PARAM_VALUE,
                e.getMessage()), 0);
        }
        if (!day.balanceStartUtc().isBefore(day.balanceEndUtc())) {
            return error(StatusCode.INVALID_SHIFT_TIME);
        }
        StatusCode timeRange = patientService.validateTimeRange(request.getPatientRecord(),
            day.balanceStartUtc(), day.balanceEndUtc().minusNanos(1));
        if (timeRange != StatusCode.OK) return error(timeRange);

        // 平衡单只展示本统计日的实际入量，打印不更新小时合计和日统计。
        BalanceStats stats = reportReader.readStandard(request.getPid(), deptId, day).balance();
        List<MonitoringGroupRecordsPB> records = balanceMapper.toGroupRecords(
            stats, deptMonMetaReader.getMonitoringParams(deptId));
        return renderer.generateBalanceReport(request.getReportPath(), day,
            request.getPatientRecord(), stats.input().groups(), records);
    }

    private MonitoringReportResult error(StatusCode statusCode) {
        return new MonitoringReportResult(ReturnCodeUtils.getReturnCode(
            config.getText().getStatusCodeMsgList(), statusCode), 0);
    }

    private final Config config;
    private final PatientMonMetaService patientMonMetaService;
    private final DeptMonMetaReader deptMonMetaReader;
    private final SettingService settingService;
    private final NursingReportReader reportReader;
    private final BalanceRecordMapper balanceMapper;
    private final MonitoringReportService renderer;
    private final StatsDayWindowResolver statsDayWindowResolver;
    private final PatientService patientService;
}
