package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecordStat;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.RouteDetails;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.FluidIntakePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.PatientRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

@Component
@Slf4j
public class MedicationIntakeService {
    public MedicationIntakeService(
        @Autowired ConfigProtoService protoService,
        @Autowired AdministrationReader administrationReader,
        @Autowired PatientRecordWriter recordWriter,
        @Autowired MedicationExecutionRecordRepository exeRecordRepo,
        @Autowired MedicationExecutionRecordStatRepository exeRecordStatRepo,
        @Autowired MedicationOrderGroupRepository orderGroupRepo,
        @Autowired MedicationExecutionActionRepository actionRepo,
        @Autowired DeptMonMetaReader deptMonMetaReader,
        @Autowired SettingsStore settingsStore
    ) {
        this.ZONE_ID = protoService.getConfig().getZoneId();
        this.administrationReader = administrationReader;
        this.recordWriter = recordWriter;
        this.exeRecordRepo = exeRecordRepo;
        this.exeRecordStatRepo = exeRecordStatRepo;
        this.orderGroupRepo = orderGroupRepo;
        this.actionRepo = actionRepo;
        this.deptMonMetaReader = deptMonMetaReader;
        this.settingsStore = settingsStore;
    }

    // 出入量查询按当前时刻补写药液，调用方持有患者用药锁及监护记录锁。
    @Transactional(propagation = Propagation.MANDATORY)
    public void refreshMedicationIntake(
        long patientId, String deptId, RecordTimeRange range, String accountId
    ) {
        rebuildMedicationIntake(patientId, deptId, range, TimeUtils.getNowUtc(), accountId);
    }

    // 执行变更后使用派生事务确定的截止时刻，与清除旧药液和重建出入量统计共同回滚。
    @Transactional(propagation = Propagation.MANDATORY)
    public void rebuildMedicationIntake(
        long patientId, String deptId, RecordTimeRange range,
        LocalDateTime calcTimeUtc, String accountId
    ) {
        Objects.requireNonNull(calcTimeUtc, "calcTimeUtc");
        LocalDateTime startUtc = range.startUtc();
        LocalDateTime endUtc = range.endExclusiveUtc();
        Map<Long, MedicationExecutionRecord> recordMap = new HashMap<>();
        for (MedicationExecutionRecord record :
            exeRecordRepo.findInProgressRecordsByPatientId(patientId, endUtc)) {
            recordMap.put(record.getId(), record);
        }
        for (MedicationExecutionRecord record :
            exeRecordRepo.findCompletedRecordsByPatientId(patientId, startUtc, endUtc)) {
            recordMap.put(record.getId(), record);
        }
        recordMap.values().removeIf(record -> record.getStartTime().isAfter(calcTimeUtc));
        if (recordMap.isEmpty()) return;

        Set<Long> orderGroupIds = recordMap.values().stream()
            .map(MedicationExecutionRecord::getMedicationOrderGroupId).collect(Collectors.toSet());
        Map<Long, MedicationDosageGroupPB> groupDosageMap = new HashMap<>();
        Map<Long, String> groupRouteCode = new HashMap<>();
        for (MedicationOrderGroup group : orderGroupRepo.findAllById(orderGroupIds)) {
            groupDosageMap.put(group.getId(),
                ProtoUtils.decodeDosageGroup(group.getMedicationDosageGroup()));
            groupRouteCode.put(group.getId(), group.getAdministrationRouteCode());
        }

        Map<Long, List<MedicationExecutionRecordStat>> recordStatMap = exeRecordStatRepo
            .findAllByPatientIdAndStatsTimeRange(patientId, startUtc, endUtc).stream()
            .filter(stat -> !stat.getStatsTime().isAfter(calcTimeUtc))
            .collect(Collectors.groupingBy(MedicationExecutionRecordStat::getExeRecordId));
        // 尚未到实际结束时间的记录从动作计算，避免使用包含未来动作的整次统计。
        recordStatMap.keySet().removeIf(recordId -> {
            MedicationExecutionRecord record = recordMap.get(recordId);
            return record == null || record.getEndTime() == null
                || record.getEndTime().isAfter(calcTimeUtc);
        });

        // 录入时间早于完成时点时没有生成完成统计，查询到时按实际动作补算。
        List<Long> recordIdsForActions = recordMap.values().stream()
            .filter(record -> !recordStatMap.containsKey(record.getId()))
            .map(MedicationExecutionRecord::getId).toList();
        Map<Long, List<MedicationExecutionAction>> actionMap = new HashMap<>();
        if (!recordIdsForActions.isEmpty()) {
            for (MedicationExecutionAction action :
                actionRepo.findByMedicationExecutionRecordIdInAndIsDeletedFalse(
                    recordIdsForActions)) {
                actionMap.computeIfAbsent(action.getMedicationExecutionRecordId(),
                    ignored -> new ArrayList<>()).add(action);
            }
        }

        // 获取用药途径信息&用药参数元数据
        Map<String, RouteDetails> routeDetailsMap =
            administrationReader.indexRouteDetailsByCode(deptId);
        Set<String> paramCodes = routeDetailsMap.values().stream()
            .map(RouteDetails::getMonitoringParamCode)
            .filter(paramCode -> paramCode != null)
            .collect(Collectors.toSet());
        Map<String, MonitoringParamPB> paramsByCode =
            deptMonMetaReader.getMonitoringParams(deptId, paramCodes);

        // 只有旧执行才需要查科室的历史基线，批内只读取一次。
        Set<String> legacyExclusions = recordMap.values().stream()
            .anyMatch(record -> record.getExcludedFromBalanceIn() == null)
            ? exclusionNames(settingsStore.legacyBalanceExclusions(deptId)) : Set.of();

        // 按观察项和时间累计用药入量。
        Map<String/*paramCode*/, Map<LocalDateTime, Double>> paramVolMap = new HashMap<>();
        for (Map.Entry<Long, MedicationExecutionRecord> entry : recordMap.entrySet()) {
            final Long recordId = entry.getKey();
            final MedicationExecutionRecord record = entry.getValue();
            final MedicationDosageGroupPB dosagePb = getDosageGroupPBOrDefault(
                record, groupDosageMap.get(record.getMedicationOrderGroupId())
            );
            Boolean excluded = record.getExcludedFromBalanceIn();
            if (excluded != null ? excluded : isExcludedFromBalanceIn(dosagePb, legacyExclusions)) {
                continue;
            }

            // 获取用药途径信息
            final String routeCode = StrUtils.isBlank(record.getAdministrationRouteCode())
                ? groupRouteCode.get(record.getMedicationOrderGroupId())
                : record.getAdministrationRouteCode();
            final RouteDetails routeDetails = routeDetailsMap.getOrDefault(routeCode, null);
            if (routeDetails == null) {
                log.error("RouteDetails not found for routeCode: {}", routeCode);
                continue;
            }
            final Boolean isContinuous = routeDetails.getIsContinuous();
            final String paramCode = routeDetails.getMonitoringParamCode();
            Map<LocalDateTime, Double> timeVolMap =
                paramVolMap.computeIfAbsent(paramCode, key -> new HashMap<>());

            // 获取用药剂量信息
            if (recordStatMap.containsKey(recordId)) {
                List<MedicationExecutionRecordStat> recordStats = recordStatMap.get(recordId);
                for (MedicationExecutionRecordStat recordStat : recordStats) {
                    LocalDateTime statsTime = recordStat.getStatsTime();
                    if (timeVolMap.containsKey(statsTime)) {
                        timeVolMap.put(statsTime,
                            timeVolMap.get(statsTime) + recordStat.getConsumedMl());
                    } else {
                        timeVolMap.put(statsTime, recordStat.getConsumedMl());
                    }
                }
            } else {
                List<MedicationExecutionAction> actions = actionMap.get(recordId);
                if (actions == null) continue;
                actions = actions.stream()
                    .sorted(Comparator.comparing(MedicationExecutionAction::getId)).toList();

                FluidIntakeData intake =
                    calcActualFluidIntake(isContinuous, dosagePb, actions, calcTimeUtc);
                for (Map.Entry<LocalDateTime, Double> statsEntry : intake.intakeMap.entrySet()) {
                    Double consumedMl =
                        timeVolMap.getOrDefault(statsEntry.getKey(), 0.0) + statsEntry.getValue();
                    timeVolMap.put(statsEntry.getKey(), consumedMl);
                }
            }
        }

        // 按编码和整点写入，随后由出入量读取流程统一取得落库后的实际记录。
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        for (Map.Entry<String, Map<LocalDateTime, Double>> entry : paramVolMap.entrySet()) {
            final String paramCode = entry.getKey();
            if (paramCode == null) continue;
            final Map<LocalDateTime, Double> timeVolMap = entry.getValue();
            MonitoringParamPB param = paramsByCode.get(paramCode);
            if (param == null) continue;
            final ValueMetaPB paramMeta = param.getValueMeta();

            for (Map.Entry<LocalDateTime, Double> timeVolEntry : timeVolMap.entrySet()) {
                final LocalDateTime statsTime = timeVolEntry.getKey();
                if (!range.contains(statsTime)) continue;
                final Double consumedMl = timeVolEntry.getValue();
                GenericValuePB valuePb = ValueMetaUtils.getValue(paramMeta, consumedMl);
                String valueStr = ValueMetaUtils.extractAndFormatParamValue(valuePb, paramMeta);

                PatientMonitoringRecord record = PatientMonitoringRecord.builder()
                    .pid(patientId)
                    .deptId(deptId)
                    .monitoringParamCode(paramCode)
                    .effectiveTime(statsTime)
                    .paramValue(ProtoUtils.encodeMonitoringValue(
                        MonitoringValuePB.newBuilder().setValue(valuePb).build()
                    ))
                    .paramValueStr(valueStr)
                    .unit(paramMeta.getUnit())
                    .source("medication")
                    .modifiedBy(accountId)
                    .modifiedAt(nowUtc)
                    .build();
                recordWriter.saveMedicationRecord(record);
            }
        }
    }

    public Boolean isRouteContinuous(String deptId, String routeCode) {
        AdministrationRoute route = administrationReader.findRouteOrDefault(deptId, routeCode);
        if (route == null) {
            log.error("Route not found for code: {}", routeCode);
            return false;
        }
        return route.getIsContinuous();
    }

    public Boolean isRouteContinuous(
        Map<String, RouteDetails> routeDetailsMap, String deptId, String routeCode
    ) {
        RouteDetails routeDetails = routeDetailsMap.get(routeCode);
        if (routeDetails != null) {
            return routeDetails.getIsContinuous();
        }
        return false;
    }

    public Boolean isRouteContinuous(MedicationOrderGroup orderGroup) {
        String routeCode = orderGroup.getAdministrationRouteCode();
        return isRouteContinuous(orderGroup.getDeptId(), routeCode);
    }

    public Boolean isRouteContinuous(
        MedicationOrderGroup orderGroup, MedicationExecutionRecord exeRec
    ) {
        if (exeRec != null && exeRec.getIsContinuous() != null) {
            return exeRec.getIsContinuous();
        }

        String routeCode = exeRec != null && !StrUtils.isBlank(exeRec.getAdministrationRouteCode())
            ? exeRec.getAdministrationRouteCode()
            : (orderGroup != null ? orderGroup.getAdministrationRouteCode() : "");
        return isRouteContinuous(orderGroup.getDeptId(), routeCode);
    }

    public Boolean isRouteContinuous(
        Map<String, RouteDetails> routeDetailsMap, MedicationOrderGroup orderGroup,
        MedicationExecutionRecord exeRec
    ) {
        if (exeRec != null && exeRec.getIsContinuous() != null) {
            return exeRec.getIsContinuous();
        }

        String routeCode = exeRec != null && !StrUtils.isBlank(exeRec.getAdministrationRouteCode())
            ? exeRec.getAdministrationRouteCode()
            : (orderGroup != null ? orderGroup.getAdministrationRouteCode() : "");
        RouteDetails routeDetails = routeDetailsMap.get(routeCode);
        if (routeDetails != null) {
            return routeDetails.getIsContinuous();
        }
        return false;
    }

    public AdministrationRoute getRoute(
        MedicationOrderGroup orderGroup, MedicationExecutionRecord exeRec
    ) {
        String routeCode = exeRec != null && !StrUtils.isBlank(exeRec.getAdministrationRouteCode())
            ? exeRec.getAdministrationRouteCode()
            : (orderGroup != null ? orderGroup.getAdministrationRouteCode() : "");
        return administrationReader.findRouteOrDefault(orderGroup.getDeptId(), routeCode);
    }

    public RouteDetails getRouteDetails(
        Map<String, RouteDetails> routeDetailsMap, MedicationOrderGroup orderGroup,
        MedicationExecutionRecord exeRec
    ) {
        String routeCode = exeRec != null && !StrUtils.isBlank(exeRec.getAdministrationRouteCode())
            ? exeRec.getAdministrationRouteCode()
            : (orderGroup != null ? orderGroup.getAdministrationRouteCode() : "");

        return routeDetailsMap.get(routeCode);
    }

    public MedicationDosageGroupPB getDosageGroupPB(
        MedicationOrderGroup orderGroup, MedicationExecutionRecord exeRec
    ) {
        MedicationDosageGroupPB dosageGroup = getDosageGroupPBOrDefault(exeRec, null);
        if (dosageGroup != null && dosageGroup.getMdCount() > 0) {
            return dosageGroup;
        }

        // 如果exeRecord的dosageGroup为空，使用orderGroup的dosageGroup
        return ProtoUtils.decodeDosageGroup(orderGroup.getMedicationDosageGroup());
    }

    public MedicationDosageGroupPB getDosageGroupPBOrDefault(
        MedicationExecutionRecord exeRec, MedicationDosageGroupPB defaultDosageGroup
    ) {
        if (exeRec != null && !StrUtils.isBlank(exeRec.getMedicationDosageGroup())) {
            MedicationDosageGroupPB dosageGroupPb = ProtoUtils.decodeDosageGroup(
                exeRec.getMedicationDosageGroup());
            if (dosageGroupPb != null && dosageGroupPb.getMdCount() > 0) {
                return dosageGroupPb;
            }
        }
        return defaultDosageGroup;
    }

    // 首次登记动作时调用。后续调速、改时、结束或同小时其他用药重建均复用该结果。
    public boolean excludeFromBalanceIn(String deptId, MedicationDosageGroupPB dosage) {
        List<String> names = settingsStore.getMedOrderGroupSettingsPB(deptId)
            .getMedicationNamesExcludedFromBalanceInList();
        return isExcludedFromBalanceIn(dosage, exclusionNames(names));
    }

    private static Set<String> exclusionNames(List<String> names) {
        return names.stream().filter(name -> !StrUtils.isBlank(name))
            .map(String::trim).collect(Collectors.toSet());
    }

    private static boolean isExcludedFromBalanceIn(
        MedicationDosageGroupPB dosageGroupPb, Set<String> excludedMedicationNames
    ) {
        if (dosageGroupPb == null || dosageGroupPb.getMdCount() != 1) return false;

        String medicationName = dosageGroupPb.getMd(0).getName();
        return !StrUtils.isBlank(medicationName)
            && excludedMedicationNames.contains(medicationName.trim());
    }

    public FluidIntakePB calcFluidIntake(
        Boolean isRouteContinuous,
        MedicationDosageGroupPB dosageGroupPb,
        List<MedicationExecutionAction> actions,
        LocalDateTime calcTimeUtc
    ) {
        return calcFluidIntakeImpl(isRouteContinuous, dosageGroupPb, actions, calcTimeUtc)
            .composeFluidIntake();
    }

    public FluidIntakeData calcActualFluidIntake(
        Boolean isRouteContinuous, MedicationDosageGroupPB dosageGroupPb,
        List<MedicationExecutionAction> actions, LocalDateTime calcTimeUtc
    ) {
        Objects.requireNonNull(calcTimeUtc, "calcTimeUtc");
        List<MedicationExecutionAction> observedActions = actions == null ? null : actions.stream()
            .filter(action -> !action.getCreatedAt().isAfter(calcTimeUtc)).toList();
        return calcFluidIntakeImpl(isRouteContinuous, dosageGroupPb, observedActions, calcTimeUtc);
    }

    public FluidIntakeData calcFluidIntakeImpl(
        Boolean isRouteContinuous,
        MedicationDosageGroupPB dosageGroupPb,
        List<MedicationExecutionAction> actions,
        LocalDateTime calcTimeUtc
    ) {
        FluidIntakeData intake = new FluidIntakeData(
            MedicationIntakeCalculator.totalVolumeMl(dosageGroupPb), calcTimeUtc, ZONE_ID);
        MedicationIntakeCalculator.replay(isRouteContinuous, actions, intake);
        return intake;
    }

    public static class FluidIntakeData extends MedicationIntakeCalculator.FluidIntakeData {
        public FluidIntakeData(Double totalMl, LocalDateTime calcTimeUtc, String zoneId) {
            super(totalMl, calcTimeUtc, zoneId);
        }
    }

    private final String ZONE_ID;

    private final AdministrationReader administrationReader;
    private final PatientRecordWriter recordWriter;
    private final MedicationExecutionRecordRepository exeRecordRepo;
    private final MedicationExecutionRecordStatRepository exeRecordStatRepo;
    private final MedicationOrderGroupRepository orderGroupRepo;
    private final MedicationExecutionActionRepository actionRepo;
    private final DeptMonMetaReader deptMonMetaReader;
    private final SettingsStore settingsStore;
}
