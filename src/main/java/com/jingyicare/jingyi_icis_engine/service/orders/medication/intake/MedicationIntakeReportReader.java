package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedExeRecordSummaryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationRateCalculationPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionActionRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderRules;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.query.MedicationReportData;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

@Service
@Slf4j
public class MedicationIntakeReportReader {
    public MedicationIntakeReportReader(
        ConfigProtoService protoService,
        MedicationIntakeService intakeService,
        MedicationOrderGroupRepository orderGroupRepo,
        MedicationExecutionRecordRepository recRepo,
        MedicationExecutionActionRepository actionRepo,
        AdministrationReader administrationReader,
        SettingsStore settingsStore,
        MedicationOrderRules orderRules
    ) {
        this.ZONE_ID = protoService.getConfig().getZoneId();
        this.intakeService = intakeService;
        this.orderGroupRepo = orderGroupRepo;
        this.recRepo = recRepo;
        this.actionRepo = actionRepo;
        this.administrationReader = administrationReader;
        this.settingsStore = settingsStore;
        this.orderRules = orderRules;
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
        return generateMedExeRecordSummaryList(
            pid, deptId, startUtc, endUtc, calcTimeUtc, useOverlapWindow, null);
    }

    public List<MedExeRecordSummaryPB> generateMedExeRecordSummaryList(
        Long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc,
        LocalDateTime calcTimeUtc, boolean useOverlapWindow, MedOrderGroupSettingsPB settings
    ) {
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
        }

        // 获取医嘱（含药品 + 用药途径）
        Map<Long, MedicationOrderGroup> orderGroupMap = new HashMap<>();
        List<MedicationOrderGroup> orderGroups =
            orderGroupRepo.findByIds(new ArrayList<>(ordGroupIds));
        for (MedicationOrderGroup orderGroup : orderGroups) {
            orderGroupMap.put(orderGroup.getId(), orderGroup);
        }

        // 获取执行动作
        Map<Long, List<MedicationExecutionAction>> actionMap = new HashMap<>();
        for (MedicationExecutionAction action :
            actionRepo.findByMedicationExecutionRecordIdInAndIsDeletedFalse(exeRecordIds)
        ) {
            Long recId = action.getMedicationExecutionRecordId();
            actionMap.computeIfAbsent(recId, k -> new ArrayList<>()).add(action);
        }

        return summaries(deptId, calcTimeUtc, settings, exeRecords, orderGroupMap, actionMap);
    }

    public List<MedExeRecordSummaryPB> reportSummaries(
        PatientSnapshotPB snapshot, String deptId, LocalDateTime startUtc, LocalDateTime endUtc,
        LocalDateTime calcTimeUtc, MedOrderGroupSettingsPB settings
    ) {
        MedicationReportData data = MedicationReportData.started(snapshot, startUtc, endUtc);
        if (data.records().isEmpty()) return List.of();
        return summaries(deptId, calcTimeUtc, settings, data.records(), data.groups(),
            data.actions());
    }

    private List<MedExeRecordSummaryPB> summaries(
        String deptId, LocalDateTime calcTimeUtc, MedOrderGroupSettingsPB settings,
        List<MedicationExecutionRecord> exeRecords, Map<Long, MedicationOrderGroup> orderGroupMap,
        Map<Long, List<MedicationExecutionAction>> actionMap
    ) {
        Set<String> routeCodes = new HashSet<>();
        for (MedicationExecutionRecord rec : exeRecords) {
            String routeCode = rec.getAdministrationRouteCode();
            if (!StrUtils.isBlank(routeCode)) routeCodes.add(routeCode);
        }
        for (MedicationOrderGroup group : orderGroupMap.values()) {
            String routeCode = group.getAdministrationRouteCode();
            if (!StrUtils.isBlank(routeCode)) routeCodes.add(routeCode);
        }
        // 获取用药途径
        Map<String, AdministrationRoute> routeMap = new HashMap<>();
        List<AdministrationRoute> routes =
            administrationReader.listConfiguredRoutes(deptId, routeCodes);
        for (AdministrationRoute route : routes) {
            routeMap.put(route.getCode(), route);
        }

        // 获取用药途径分组
        Map<Integer, String> routeGroupMap = administrationReader.listRouteGroupNames();

        MedOrderGroupSettingsPB medOrderGroupSettings =
            settings == null ? settingsStore.getMedOrderGroupSettingsPB(deptId) : settings;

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
            MedicationIntakeService.FluidIntakeData intake = intakeService.calcFluidIntakeImpl(
                route.getIsContinuous(), dosageGroupPb, actions, calcTimeUtc
            );
            // 医嘱名称
            String dosageGroupDisplayName = orderRules.getDosageGroupDisplayName(
                medOrderGroupSettings, dosageGroupPb
            );
            // 首个执行动作的速度/药速
            MedicationExecutionAction firstAction = actions.get(0);
            MedicationRateCalculationPB firstRate =
                ProtoUtils.decodeMedicationRateCalculation(firstAction.getMedicationRate());
            String rateStr = "";
            if (route.getGroupId()
                == MedicationOrderEnums.ADMINISTRATION_ROUTE_GROUP_INFUSION_PUMP) {
                if (firstRate != null && firstRate.getDoseRateAmount() > 0) {
                    rateStr = firstRate.getDoseRateAmount() + firstRate.getDoseRateUnit();
                } else {
                    rateStr = (firstAction.getAdministrationRate() + "ml/h");
                }
            }

            MedExeRecordSummaryPB summary = MedExeRecordSummaryPB.newBuilder()
                .setDosageGroupDisplayName(dosageGroupDisplayName)
                .setStartTimeIso8601(TimeUtils.toIso8601String(rec.getStartTime(), ZONE_ID))
                .setIntakeMl(
                    ValueMetaUtils.normalize(intake.getUsedMl(), Consts.MED_ML_DECIMAL_PLACES))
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
    private final MedicationIntakeService intakeService;
    private final MedicationOrderGroupRepository orderGroupRepo;
    private final MedicationExecutionRecordRepository recRepo;
    private final MedicationExecutionActionRepository actionRepo;
    private final AdministrationReader administrationReader;
    private final SettingsStore settingsStore;
    private final MedicationOrderRules orderRules;
}
