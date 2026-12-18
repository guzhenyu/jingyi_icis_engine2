package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.PatientRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.query.MedicationReportData;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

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

    // 调用方持患者用药锁及监护记录锁。护理单传本次出单的名单，未传时按当前科室配置。
    @Transactional(propagation = Propagation.MANDATORY)
    public void refreshMedicationIntake(
        long patientId, String deptId, RecordTimeRange range, String accountId,
        BalanceExclusions exclusions
    ) {
        rebuildMedicationIntake(patientId, deptId, range, TimeUtils.getNowUtc(), accountId,
            exclusions, false);
    }

    // 实际入量仍按当前时刻写回。仅返回护理单中需要替换的小时，含提前登记的单次用药。
    @Transactional(propagation = Propagation.MANDATORY)
    public List<MonitoringRecordFact> refreshForNursingReport(
        long patientId, String deptId, RecordTimeRange range, String accountId
    ) {
        return rebuildMedicationIntake(patientId, deptId, range, TimeUtils.getNowUtc(), accountId,
            null, true);
    }

    // 执行变更后使用派生事务确定的截止时刻，与清除旧药液和重建出入量统计共同回滚。
    @Transactional(propagation = Propagation.MANDATORY)
    public void rebuildMedicationIntake(
        long patientId, String deptId, RecordTimeRange range,
        LocalDateTime calcTimeUtc, String accountId
    ) {
        rebuildMedicationIntake(patientId, deptId, range, calcTimeUtc, accountId, null, false);
    }

    private List<MonitoringRecordFact> rebuildMedicationIntake(
        long patientId, String deptId, RecordTimeRange range, LocalDateTime calcTimeUtc,
        String accountId, BalanceExclusions exclusions, boolean forNursingReport
    ) {
        IntakeHours batch = collectHours(patientId, deptId, range, calcTimeUtc, exclusions,
            forNursingReport);
        recordWriter.deleteMedicationHours(patientId, batch.excludedOnly(), accountId);
        List<MedicationIntakeProjection.Hour> hours = batch.included();
        if (hours.isEmpty() && batch.early().isEmpty()) return List.of();
        Set<String> paramCodes = new HashSet<>();
        for (MedicationIntakeProjection.Hour hour : hours) paramCodes.add(hour.paramCode());
        for (MedicationIntakeProjection.Hour hour : batch.early()) {
            paramCodes.add(hour.paramCode());
        }
        Map<String, MonitoringParamPB> paramsByCode =
            deptMonMetaReader.getMonitoringParams(deptId, paramCodes);

        // 按编码和整点写入，随后由出入量读取流程统一取得落库后的实际记录。
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        for (MonitoringRecordFact fact :
            MedicationIntakeProjection.project(range, paramsByCode, hours)) {
            PatientMonitoringRecord record = PatientMonitoringRecord.builder()
                .pid(patientId)
                .deptId(deptId)
                .monitoringParamCode(fact.paramCode())
                .effectiveTime(fact.effectiveTime())
                .paramValue(ProtoUtils.encodeMonitoringValue(fact.value()))
                .paramValueStr(fact.valueText())
                .unit(fact.unit())
                .source(fact.source())
                .modifiedBy(accountId)
                .modifiedAt(nowUtc)
                .build();
            recordWriter.saveMedicationRecord(record);
        }
        return MedicationIntakeProjection.projectReportChanges(
            range, paramsByCode, hours, batch.early());
    }

    // 调用方持患者用药锁。按实时口径返回计入的逐执行小时量，保留来源以供快照对账。
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public List<MedicationIntakeProjection.Hour> readHours(
        long patientId, String deptId, RecordTimeRange range, LocalDateTime calcTimeUtc
    ) {
        return List.copyOf(collectHours(
            patientId, deptId, range, calcTimeUtc, null, false).included());
    }

    private record IntakeHours(
        List<MedicationIntakeProjection.Hour> included,
        List<MedicationIntakeProjection.Hour> excluded,
        List<MedicationIntakeProjection.Hour> early
    ) {
        // 只清理由排除药品独占的编码和整点。其他执行明确登记的零量也占用该时点。
        Map<String, Set<LocalDateTime>> excludedOnly() {
            if (excluded.isEmpty()) return Map.of();
            Map<String, Set<LocalDateTime>> times = new HashMap<>();
            for (MedicationIntakeProjection.Hour hour : excluded) {
                times.computeIfAbsent(hour.paramCode(), key -> new HashSet<>()).add(hour.hourUtc());
            }
            for (MedicationIntakeProjection.Hour hour : included) {
                Set<LocalDateTime> candidates = times.get(hour.paramCode());
                if (candidates != null) candidates.remove(hour.hourUtc());
            }
            times.values().removeIf(Set::isEmpty);
            return times;
        }
    }

    private IntakeHours collectHours(
        long patientId, String deptId, RecordTimeRange range, LocalDateTime calcTimeUtc,
        BalanceExclusions suppliedExclusions, boolean forNursingReport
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
        if (!forNursingReport) {
            recordMap.values().removeIf(record -> record.getStartTime().isAfter(calcTimeUtc));
        }
        if (recordMap.isEmpty()) return new IntakeHours(List.of(), List.of(), List.of());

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

        return projectHours(deptId, range, calcTimeUtc, suppliedExclusions, forNursingReport,
            recordMap, groupDosageMap, groupRouteCode, recordStatMap, actionMap);
    }

    public record ReportFacts(
        List<MonitoringRecordFact> actual, List<MonitoringRecordFact> replacements
    ) {}

    /** 只从给药快照回放动作，显示分组、药品排除名单和观察精度使用当前科室配置。 */
    public ReportFacts projectReportIntake(
        PatientSnapshotPB snapshot, String deptId, RecordTimeRange range,
        LocalDateTime calcTimeUtc, BalanceExclusions exclusions
    ) {
        MedicationReportData data = MedicationReportData.overlapping(snapshot,
            range.startUtc(), range.endExclusiveUtc());
        if (data.records().isEmpty()) return new ReportFacts(List.of(), List.of());

        Map<Long, MedicationExecutionRecord> records = new HashMap<>();
        for (MedicationExecutionRecord record : data.records()) records.put(record.getId(), record);
        Map<Long, MedicationDosageGroupPB> dosages = new HashMap<>();
        Map<Long, String> routes = new HashMap<>();
        data.groups().forEach((id, group) -> {
            dosages.put(id, ProtoUtils.decodeDosageGroup(group.getMedicationDosageGroup()));
            routes.put(id, group.getAdministrationRouteCode());
        });
        Map<Long, List<MedicationExecutionRecordStat>> stats = new HashMap<>();
        data.stats().forEach((id, hours) -> {
            LocalDateTime end = records.get(id).getEndTime();
            if (end == null || end.isAfter(calcTimeUtc)) return;
            List<MedicationExecutionRecordStat> actual = hours.stream()
                .filter(hour -> !hour.getStatsTime().isAfter(calcTimeUtc)).toList();
            if (!actual.isEmpty()) stats.put(id, actual);
        });
        IntakeHours batch = projectHours(deptId, range, calcTimeUtc, exclusions, true,
            records, dosages, routes, stats, data.actions());
        Set<String> codes = new HashSet<>();
        batch.included().forEach(hour -> codes.add(hour.paramCode()));
        batch.early().forEach(hour -> codes.add(hour.paramCode()));
        if (codes.isEmpty()) return new ReportFacts(List.of(), List.of());
        Map<String, MonitoringParamPB> params =
            deptMonMetaReader.getMonitoringParams(deptId, codes);
        return new ReportFacts(
            MedicationIntakeProjection.project(range, params, batch.included()),
            MedicationIntakeProjection.projectReportChanges(
                range, params, batch.included(), batch.early()));
    }

    private IntakeHours projectHours(
        String deptId, RecordTimeRange range, LocalDateTime calcTimeUtc,
        BalanceExclusions suppliedExclusions, boolean forNursingReport,
        Map<Long, MedicationExecutionRecord> recordMap,
        Map<Long, MedicationDosageGroupPB> groupDosageMap, Map<Long, String> groupRouteCode,
        Map<Long, List<MedicationExecutionRecordStat>> recordStatMap,
        Map<Long, List<MedicationExecutionAction>> actionMap
    ) {
        LocalDateTime endUtc = range.endExclusiveUtc();
        Map<String, RouteDetails> routeDetailsMap =
            administrationReader.indexRouteDetailsByCode(deptId);

        BalanceExclusions exclusions = suppliedExclusions != null ? suppliedExclusions
            : BalanceExclusions.from(settingsStore.getMedOrderGroupSettingsPB(deptId));

        // 已完成执行优先读取已存小时统计，其余执行回放有效动作。
        List<MedicationIntakeProjection.Hour> included = new ArrayList<>();
        List<MedicationIntakeProjection.Hour> excluded = new ArrayList<>();
        List<MedicationIntakeProjection.Hour> early = new ArrayList<>();
        for (Map.Entry<Long, MedicationExecutionRecord> entry : recordMap.entrySet()) {
            final Long recordId = entry.getKey();
            final MedicationExecutionRecord record = entry.getValue();
            final MedicationDosageGroupPB dosagePb = getDosageGroupPBOrDefault(
                record, groupDosageMap.get(record.getMedicationOrderGroupId())
            );
            boolean excludedFromBalance = exclusions.excludes(dosagePb);
            List<MedicationIntakeProjection.Hour> hours = excludedFromBalance ? excluded : included;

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
            if (StrUtils.isBlank(paramCode)) continue;
            if (recordStatMap.containsKey(recordId)) {
                List<MedicationExecutionRecordStat> recordStats = recordStatMap.get(recordId);
                for (MedicationExecutionRecordStat recordStat : recordStats) {
                    LocalDateTime time = recordStat.getStatsTime();
                    if (!range.contains(time)) continue;
                    hours.add(new MedicationIntakeProjection.Hour(recordId, routeCode, paramCode,
                        time, recordStat.getConsumedMl(),
                        MedicationIntakeProjection.Source.STORED_STAT));
                }
            } else {
                List<MedicationExecutionAction> actions = actionMap.get(recordId);
                if (actions == null) continue;
                actions = actions.stream()
                    .sorted(Comparator.comparing(MedicationExecutionAction::getId)).toList();

                FluidIntakeData intake =
                    calcActualFluidIntake(isContinuous, dosagePb, actions, calcTimeUtc);
                intake.intakeMap.forEach((time, ml) -> {
                    if (range.contains(time)) {
                        hours.add(new MedicationIntakeProjection.Hour(recordId, routeCode,
                            paramCode, time, ml, MedicationIntakeProjection.Source.ACTIONS));
                    }
                });
                // 护理单展示已登记的单次给药量。持续输注只算到当前时刻，不外推泵速。
                if (!forNursingReport || excludedFromBalance || isContinuous
                    || intake.isLeftZero()) continue;
                List<MedicationExecutionAction> upcoming = actions.stream()
                    .filter(action -> action.getCreatedAt().isAfter(calcTimeUtc)
                        && action.getCreatedAt().isBefore(endUtc)
                        && action.getIntakeVolMl() != null && action.getIntakeVolMl() > 0)
                    .toList();
                if (upcoming.isEmpty()) continue;
                FluidIntakeData pending = new FluidIntakeData(
                    intake.getRemainingMl(), endUtc, ZONE_ID);
                MedicationIntakeCalculator.replay(false, upcoming, pending);
                pending.intakeMap.forEach((time, ml) -> {
                    if (range.contains(time)) {
                        early.add(new MedicationIntakeProjection.Hour(recordId, routeCode,
                            paramCode, time, ml, MedicationIntakeProjection.Source.ACTIONS));
                    }
                });
            }
        }
        return new IntakeHours(included, excluded, early);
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
