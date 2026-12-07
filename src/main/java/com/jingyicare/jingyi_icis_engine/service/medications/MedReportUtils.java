package com.jingyicare.jingyi_icis_engine.service.medications;

import java.time.LocalDateTime;
import java.util.*;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.*;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedicationIntake.IntakeRefreshPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;

import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.service.*;
import com.jingyicare.jingyi_icis_engine.service.medications.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.reports.*;
import com.jingyicare.jingyi_icis_engine.service.reports.common.PatientNursingReportInvalidationService;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.tubes.*;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Component
@Slf4j
public class MedReportUtils {
    public MedReportUtils(
        @Autowired ConfigProtoService protoService,
        @Autowired PatientNursingReportInvalidationService reportUtils,
        @Autowired MedMonitoringService medMonService,
        @Autowired MonitoringConfig monConfig,
        @Autowired DeptMonMetaReader deptMonMetaReader,
        @Autowired PatientMonMetaService patientMonMetaService,
        @Autowired PatientMonitoringService patMonService,
        @Autowired MonitoringRecordUtils monRecUtils,
        @Autowired PatientTubeImpl patientTubeImpl,
        @Autowired MedicationOrderGroupRepository orderGroupRepo,
        @Autowired MedicationExecutionRecordRepository recRepo,
        @Autowired MedicationExecutionActionRepository actionRepo,
        @Autowired AdministrationRouteRepository routeRepo,
        @Autowired AdministrationRouteGroupRepository routeGroupRepo,
        @Autowired SettingsStore settingsStore,
        @Autowired MedicationConfig medConfig
    ) {
        this.ZONE_ID = protoService.getConfig().getZoneId();
        this.reportUtils = reportUtils;
        this.medMonService = medMonService;
        this.monConfig = monConfig;
        this.deptMonMetaReader = deptMonMetaReader;
        this.patientMonMetaService = patientMonMetaService;
        this.patMonService = patMonService;
        this.monRecUtils = monRecUtils;
        this.patientTubeImpl = patientTubeImpl;
        this.orderGroupRepo = orderGroupRepo;
        this.actionRepo = actionRepo;
        this.recRepo = recRepo;
        this.routeRepo = routeRepo;
        this.routeGroupRepo = routeGroupRepo;
        this.settingsStore = settingsStore;
        this.medConfig = medConfig;
    }

    /**
     * 生成病人某时间段内的用药执行记录汇总。
     *
     * @param useOverlapWindow
     *   false：按“首个执行动作在 [startUtc, endUtc)”筛选（已完成 & 未完成）
     *   true ：按“时间区间与 [startUtc, endUtc) 有重叠”筛选：
     *          - 已完成： [startTime, endTime) 与窗口重叠
     *          - 未完成： [startTime, expectedEndTime) 与窗口重叠（需已有至少一个执行动作）
     */
    public List<MedExeRecordSummaryPB> generateMedExeRecordSummaryList(
        Long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc,
        LocalDateTime calcTimeUtc, boolean useOverlapWindow
    ) {
        Set<String> routeCodes = new HashSet<>();

        // 获取执行记录
        List<MedicationExecutionRecord> exeRecords = useOverlapWindow ?
            getOverlappedExeRecords(pid, startUtc, endUtc) :
            getStartedExeRecords(pid, startUtc, endUtc);
        if (exeRecords.isEmpty()) return Collections.emptyList();

        Set<Long> ordGroupIds = new HashSet<>();
        List<Long> exeRecordIds = new ArrayList<>();
        for (MedicationExecutionRecord rec : exeRecords) {
            exeRecordIds.add(rec.getId());
            if (rec.getMedicationOrderGroupId() != null) {
                ordGroupIds.add(rec.getMedicationOrderGroupId());
            }
            String routeCode = rec.getAdministrationRouteCode();
            if (!StrUtils.isBlank(routeCode)) routeCodes.add(routeCode);
        }

        // 获取医嘱（含药品 + 用药途径）
        Map<Long, MedicationOrderGroup> orderGroupMap = new HashMap<>();
        for (MedicationOrderGroup orderGroup : orderGroupRepo.findByIds(new ArrayList<>(ordGroupIds))) {
            orderGroupMap.put(orderGroup.getId(), orderGroup);
            String routeCode = orderGroup.getAdministrationRouteCode();
            if (!StrUtils.isBlank(routeCode)) routeCodes.add(routeCode);
        }

        // 获取执行动作
        Map<Long, List<MedicationExecutionAction>> actionMap = new HashMap<>();
        for (MedicationExecutionAction action :
            actionRepo.findByMedicationExecutionRecordIdInAndIsDeletedFalse(exeRecordIds)
        ) {
            Long recId = action.getMedicationExecutionRecordId();
            actionMap.computeIfAbsent(recId, k -> new ArrayList<>()).add(action);
        }

        // 获取用药途径
        Map<String, AdministrationRoute> routeMap = new HashMap<>();
        for (AdministrationRoute route : routeRepo.findByDeptIdAndCodeIn(deptId, new ArrayList<>(routeCodes))) {
            routeMap.put(route.getCode(), route);
        }

        // 获取用药途径分组
        Map<Integer, String> routeGroupMap = new HashMap<>();
        for (AdministrationRouteGroup group : routeGroupRepo.findAll()) {
            routeGroupMap.put(group.getId(), group.getName());
        }

        MedOrderGroupSettingsPB medOrderGroupSettings =
            settingsStore.getMedOrderGroupSettingsPB(deptId);

        // 获取液体量使用数据
        List<MedExeRecordSummaryPB> summaries = new ArrayList<>();
        for (MedicationExecutionRecord rec : exeRecords) {
            MedicationOrderGroup orderGroup = orderGroupMap.get(rec.getMedicationOrderGroupId());
            List<MedicationExecutionAction> actions = actionMap.get(rec.getId());
            if (orderGroup == null || actions == null || actions.isEmpty()) {
                log.error("Missing orderGroup or actions: recId={}, orderGroupId={}, actions={}",
                    rec.getId(), rec.getMedicationOrderGroupId(), actions);
                continue;
            }
            actions.sort(Comparator.comparing(MedicationExecutionAction::getId));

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
                continue;
            }

            // 获取用药途径
            String routeCode = StrUtils.isBlank(rec.getAdministrationRouteCode()) ?
                orderGroup.getAdministrationRouteCode() : rec.getAdministrationRouteCode();
            if (StrUtils.isBlank(routeCode)) {
                log.error("Missing administrationRouteCode: recId={}, orderGroupId={}",
                    rec.getId(), rec.getMedicationOrderGroupId());
                continue;
            }
            AdministrationRoute route = routeMap.get(routeCode);
            if (route == null) {
                log.error("Missing administrationRoute: recId={}, routeCode={}",
                    rec.getId(), routeCode);
                continue;
            }
            String routeGroupName = routeGroupMap.getOrDefault(route.getGroupId(), "");

            // 生成汇总
            MedMonitoringService.FluidIntakeData intake = medMonService.calcFluidIntakeImpl(
                route.getIsContinuous(), dosageGroupPb, actions, calcTimeUtc
            );
            // 医嘱名称
            String dosageGroupDisplayName = medConfig.getDosageGroupDisplayName(
                medOrderGroupSettings, dosageGroupPb
            );
            // 首个执行动作的速度/药速
            MedicationExecutionAction firstAction = actions.get(0);
            MedicationRateCalculationPB firstRate =
                ProtoUtils.decodeMedicationRateCalculation(firstAction.getMedicationRate());
            String rateStr = "";
            if (route.getGroupId() == 0/*微泵组*/) {  // administration_route_group.id
                if (firstRate != null && firstRate.getDoseRateAmount() > 0) {
                    rateStr = firstRate.getDoseRateAmount() + firstRate.getDoseRateUnit();
                } else {
                    rateStr = (firstAction.getAdministrationRate() + "ml/h");
                }
            }
            
            MedExeRecordSummaryPB summary = MedExeRecordSummaryPB.newBuilder()
                .setDosageGroupDisplayName(dosageGroupDisplayName)
                .setStartTimeIso8601(TimeUtils.toIso8601String(rec.getStartTime(), ZONE_ID))
                .setIntakeMl(ValueMetaUtils.normalize(intake.getUsedMl(), Consts.MED_ML_DECIMAL_PLACES))
                .setIntakeGroupId(route.getGroupId())
                .setIntakeGroupName(routeGroupName)
                .setAdminCode(route.getCode())
                .setAdminName(route.getName())
                .setRateStr(rateStr)
                .build();
            summaries.add(summary);
        }

        summaries.sort(Comparator
            .comparing(MedExeRecordSummaryPB::getStartTimeIso8601)
            .thenComparing(MedExeRecordSummaryPB::getDosageGroupDisplayName)
        );

        return summaries;
    }

    // 动作提交后从事务外调用，患者分组读取及按需初始化先独立完成。
    Optional<IntakeRefreshPB> prepareIntakeRefresh(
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
        AdministrationRoute route = routeRepo.findByDeptIdAndCode(deptId, routeCode).orElse(null);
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

        MedMonitoringService.FluidIntakeData oldIntake = medMonService.calcFluidIntakeImpl(
            route.getIsContinuous(), dosageGroupPb, oldActions, calcTimeUtc);
        MedMonitoringService.FluidIntakeData newIntake = medMonService.calcFluidIntakeImpl(
            route.getIsContinuous(), dosageGroupPb, newActions, calcTimeUtc);
        Optional<MedIntakeTimeRange> affectedTimeRange = MedIntakeTimeRange.calculate(
            rec, oldActions, newActions, oldIntake, newIntake);

        // 获取最终影响的时间段，批量标记相关护理单记录为脏
        if (affectedTimeRange.isEmpty()) {
            log.warn("无用药入量重算时间范围：recId={}，oldActions={}，newActions={}",
                rec.getId(), oldActions, newActions);
            return Optional.empty();
        }
        MedIntakeTimeRange timeRange = affectedTimeRange.get();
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
    void refreshIntakeAndInvalidateReport(IntakeRefreshPB refresh) {
        long pid = refresh.getPatientId();
        String deptId = refresh.getDeptId();
        String accountId = refresh.getAccountId();
        LocalDateTime startUtc = TimeUtils.fromIso8601String(refresh.getStartTimeIso8601(), "UTC");
        LocalDateTime endUtc = TimeUtils.fromIso8601String(refresh.getEndTimeIso8601(), "UTC");
        if (startUtc == null || endUtc == null || startUtc.isAfter(endUtc)) {
            throw new IllegalArgumentException("无效的用药入量重算时间范围");
        }
        MedIntakeTimeRange timeRange = new MedIntakeTimeRange(startUtc, endUtc);

        Map<String, MonitoringParamPB> monitoringParams =
            deptMonMetaReader.getMonitoringParams(deptId);
        String monitoringParamCode = refresh.getMonitoringParamCode();
        if (!StrUtils.isBlank(monitoringParamCode)) {
            monRecUtils.deleteRecords(pid, monitoringParamCode, startUtc, endUtc, accountId);
            patMonService.refreshBalanceGroupRecordStats(monitoringParams, pid, deptId, startUtc,
                timeRange.queryEndUtc(), refresh.getGroupsList(), accountId);
        }
        // 在派生锁内取失效时间，较早准备的请求晚执行时也不会写回更早的时间。
        reportUtils.updateLatestDataTime(pid, deptId, startUtc, endUtc, TimeUtils.getNowUtc());
    }

    private List<MedicationExecutionRecord> getOverlappedExeRecords(
        Long pid, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        List<MedicationExecutionRecord> result = new ArrayList<>();

        // 未完成的执行记录
        // - exeRecord.startTime != null &&
        // - exeRecord.endTime == null &&
        // - exeRecord.startTime < endUtc）
        result.addAll(recRepo.findInProgressRecordsByPatientId(pid, endUtc));

        // 已完成的执行记录
        // - exeRecord.startTime != null && 
        // - exeRecord.endTime != null &&
        // - exeRecord.endTime > startUtc &&
        // - exeRecord.startTime < endUtc
        result.addAll(recRepo.findCompletedRecordsByPatientId(pid, startUtc, endUtc));

        return result;
    }

    private List<MedicationExecutionRecord> getStartedExeRecords(
        Long pid, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return recRepo.findStartedRecordsByPatientId(pid, startUtc, endUtc);
    }

    private final String ZONE_ID;
    private final PatientNursingReportInvalidationService reportUtils;
    private final MedMonitoringService medMonService;
    private final MonitoringConfig monConfig;
    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientMonMetaService patientMonMetaService;
    private final PatientMonitoringService patMonService;
    private final MonitoringRecordUtils monRecUtils;
    private final PatientTubeImpl patientTubeImpl;
    private final MedicationOrderGroupRepository orderGroupRepo;
    private final MedicationExecutionRecordRepository recRepo;
    private final MedicationExecutionActionRepository actionRepo;
    private final AdministrationRouteRepository routeRepo;
    private final AdministrationRouteGroupRepository routeGroupRepo;

    private final SettingsStore settingsStore;
    private final MedicationConfig medConfig;
}
