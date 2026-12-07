package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.RouteDetails;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedicationIntake.IntakeRefreshPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonitoringConfig;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.reports.common.*;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientTubeImpl;
import com.jingyicare.jingyi_icis_engine.utils.MonitoringRecordUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationIntakeRefreshService {
    public MedicationIntakeRefreshService(
        PatientNursingReportInvalidationService reportInvalidation,
        MedicationIntakeService intakeService,
        MonitoringConfig monConfig,
        DeptMonMetaReader deptMonMetaReader,
        PatientMonMetaService patientMonMetaService,
        PatientMonitoringService patMonService,
        MonitoringRecordUtils monRecUtils,
        PatientTubeImpl patientTubeImpl,
        AdministrationReader administrationReader
    ) {
        this.reportInvalidation = reportInvalidation;
        this.intakeService = intakeService;
        this.monConfig = monConfig;
        this.deptMonMetaReader = deptMonMetaReader;
        this.patientMonMetaService = patientMonMetaService;
        this.patMonService = patMonService;
        this.monRecUtils = monRecUtils;
        this.patientTubeImpl = patientTubeImpl;
        this.administrationReader = administrationReader;
    }

    // 动作提交后从事务外调用，患者分组读取及按需初始化先独立完成。
    public Optional<IntakeRefreshPB> prepareIntakeRefresh(
        MedicationOrderGroup orderGroup, MedicationExecutionRecord rec,
        List<MedicationExecutionAction> oldActions,
        List<MedicationExecutionAction> newActions,
        Map<String, RouteDetails> routeDetailsMap,
        LocalDateTime calcTimeUtc,
        String accountId
    ) {
        final Long pid = orderGroup.getPatientId();
        final String deptId = orderGroup.getDeptId();
        if (pid == null || pid <= 0 || StrUtils.isBlank(deptId)) {
            log.error("无法重算医嘱入量，患者 ID 无效或科室 ID 为空：orderGroupId={}, pid={}, deptId={}",
                orderGroup.getId(), pid, deptId);
            return Optional.empty();
        }

        // 用药分组
        MedicationDosageGroupPB dosageGroupPb = null;
        if (!StrUtils.isBlank(rec.getMedicationDosageGroup())) {
            dosageGroupPb = ProtoUtils.decodeDosageGroup(rec.getMedicationDosageGroup());
        }
        if (dosageGroupPb == null) {
            dosageGroupPb = ProtoUtils.decodeDosageGroup(orderGroup.getMedicationDosageGroup());
        }
        if (dosageGroupPb == null) {
            log.error("Missing dosageGroup: recId={}, orderGroupId={}",
                rec.getId(), rec.getMedicationOrderGroupId());
            return Optional.empty();
        }

        // 获取用药途径
        String routeCode = StrUtils.isBlank(rec.getAdministrationRouteCode()) ?
            orderGroup.getAdministrationRouteCode() : rec.getAdministrationRouteCode();
        if (StrUtils.isBlank(routeCode)) {
            log.error("Missing administrationRouteCode: recId={}, orderGroupId={}",
                rec.getId(), rec.getMedicationOrderGroupId());
            return Optional.empty();
        }
        AdministrationRoute route =
            administrationReader.findConfiguredRoute(deptId, routeCode).orElse(null);
        if (route == null) {
            log.error("Missing administrationRoute: recId={}, routeCode={}",
                rec.getId(), routeCode);
            return Optional.empty();
        }

        // 统计两组执行动作影响的时间段
        log.info("准备用药入量重算：pid={}，deptId={}，orderGroupId={}，exeRecId={}，"
                + "旧动作数={}，新动作数={}",
            pid, deptId, orderGroup.getId(), rec.getId(),
            oldActions == null ? 0 : oldActions.size(),
            newActions == null ? 0 : newActions.size());

        MedicationIntakeService.FluidIntakeData oldIntake = intakeService.calcFluidIntakeImpl(
            route.getIsContinuous(), dosageGroupPb, oldActions, calcTimeUtc);
        MedicationIntakeService.FluidIntakeData newIntake = intakeService.calcFluidIntakeImpl(
            route.getIsContinuous(), dosageGroupPb, newActions, calcTimeUtc);
        Optional<MedicationIntakeTimeRange> affectedTimeRange = MedicationIntakeTimeRange.calculate(
            rec, oldActions, newActions, oldIntake, newIntake);

        // 获取最终影响的时间段，批量标记相关护理单记录为脏
        if (affectedTimeRange.isEmpty()) {
            log.warn("无用药入量重算时间范围：recId={}，oldActions={}，newActions={}",
                rec.getId(), oldActions, newActions);
            return Optional.empty();
        }
        MedicationIntakeTimeRange timeRange = affectedTimeRange.get();
        Pair<LocalDateTime, LocalDateTime> queryUtcTimeRange = monConfig.normalizePmrQueryTimeRange(
            MonEnums.GROUP_TYPE_BALANCE, deptId, timeRange.startUtc(), timeRange.queryEndUtc()
        );
        List<String> tubeParamCodes = patientTubeImpl.getMonitoringParamCodes(
            pid, queryUtcTimeRange.getFirst(), queryUtcTimeRange.getSecond()
        );
        List<MonitoringGroupBetaPB> groups = patientMonMetaService.listPatientMonitoringGroups(
            pid, deptId, MonEnums.GROUP_TYPE_BALANCE, tubeParamCodes, accountId);
        IntakeRefreshPB.Builder refresh = IntakeRefreshPB.newBuilder()
            .setPatientId(pid).setDeptId(deptId).setAccountId(accountId)
            .setStartTimeIso8601(TimeUtils.toIso8601StringWithNanos(timeRange.startUtc(), "UTC"))
            .setEndTimeIso8601(TimeUtils.toIso8601StringWithNanos(timeRange.endUtc(), "UTC"))
            .addAllGroups(groups);
        RouteDetails routeDetails = routeDetailsMap.get(routeCode);
        if (routeDetails != null && !StrUtils.isBlank(routeDetails.getMonitoringParamCode())) {
            refresh.setMonitoringParamCode(routeDetails.getMonitoringParamCode());
        }
        return Optional.of(refresh.build());
    }

    // 在患者用药锁的事务内消费布局，并基于已提交的用药数据刷新入量。
    @Transactional(propagation = Propagation.MANDATORY)
    public void refreshIntakeAndInvalidateReport(IntakeRefreshPB refresh) {
        long pid = refresh.getPatientId();
        String deptId = refresh.getDeptId();
        String accountId = refresh.getAccountId();
        LocalDateTime startUtc = TimeUtils.fromIso8601String(refresh.getStartTimeIso8601(), "UTC");
        LocalDateTime endUtc = TimeUtils.fromIso8601String(refresh.getEndTimeIso8601(), "UTC");
        if (startUtc == null || endUtc == null || startUtc.isAfter(endUtc)) {
            throw new IllegalArgumentException("无效的用药入量重算时间范围");
        }
        MedicationIntakeTimeRange timeRange = new MedicationIntakeTimeRange(startUtc, endUtc);

        Map<String, MonitoringParamPB> monitoringParams =
            deptMonMetaReader.getMonitoringParams(deptId);
        String monitoringParamCode = refresh.getMonitoringParamCode();
        if (!StrUtils.isBlank(monitoringParamCode)) {
            monRecUtils.deleteRecords(pid, monitoringParamCode, startUtc, endUtc, accountId);
            patMonService.refreshBalanceGroupRecordStats(monitoringParams, pid, deptId, startUtc,
                timeRange.queryEndUtc(), refresh.getGroupsList(), accountId);
        }
        // 在派生锁内取失效时间，较早准备的请求晚执行时也不会写回更早的时间。
        reportInvalidation.updateLatestDataTime(
            pid, deptId, startUtc, endUtc, TimeUtils.getNowUtc());
    }

    private final PatientNursingReportInvalidationService reportInvalidation;
    private final MedicationIntakeService intakeService;
    private final MonitoringConfig monConfig;
    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientMonMetaService patientMonMetaService;
    private final PatientMonitoringService patMonService;
    private final MonitoringRecordUtils monRecUtils;
    private final PatientTubeImpl patientTubeImpl;
    private final AdministrationReader administrationReader;
}
