package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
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
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.PatientRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationIntakeRefreshService {
    public MedicationIntakeRefreshService(
        MedicationIntakeService intakeService,
        StatsDayWindowResolver statsDayWindowResolver,
        PatientMonMetaService patientMonMetaService,
        PatientMonitoringService patMonService,
        PatientRecordWriter recordWriter,
        PatientDrainageReader patientDrainageReader,
        AdministrationReader administrationReader
    ) {
        this.intakeService = intakeService;
        this.statsDayWindowResolver = statsDayWindowResolver;
        this.patientMonMetaService = patientMonMetaService;
        this.patMonService = patMonService;
        this.recordWriter = recordWriter;
        this.patientDrainageReader = patientDrainageReader;
        this.administrationReader = administrationReader;
    }

    // 动作提交后计算影响范围，保留旧动作所在的统计日，供失败时人工补算。
    public Optional<IntakeRefreshPlan> planIntakeRefresh(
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
        // 获取用药途径
        String routeCode = StrUtils.isBlank(rec.getAdministrationRouteCode()) ?
            orderGroup.getAdministrationRouteCode() : rec.getAdministrationRouteCode();
        AdministrationRoute route = StrUtils.isBlank(routeCode) ? null
            : administrationReader.findConfiguredRoute(deptId, routeCode).orElse(null);
        MedicationIntakeService.FluidIntakeData oldIntake = null;
        MedicationIntakeService.FluidIntakeData newIntake = null;
        String paramCode = null;
        if (dosageGroupPb != null && route != null) {
            oldIntake = intakeService.calcActualFluidIntake(
                route.getIsContinuous(), dosageGroupPb, oldActions, calcTimeUtc);
            newIntake = intakeService.calcActualFluidIntake(
                route.getIsContinuous(), dosageGroupPb, newActions, calcTimeUtc);
            RouteDetails routeDetails = routeDetailsMap.get(routeCode);
            if (routeDetails != null) paramCode = routeDetails.getMonitoringParamCode();
        } else {
            // 缺少入量配置时，仍按有效动作定位需要失效的护理单。
            log.warn("无法计算用药入量，recId={}，routeCode={}，剂量已配置={}",
                rec.getId(), routeCode, dosageGroupPb != null);
        }

        MedicationIntakeTimeRange.AffectedRanges ranges =
            MedicationIntakeTimeRange.calculateAffectedRanges(
                rec, oldActions, newActions, oldIntake, newIntake, calcTimeUtc);
        if (ranges.combined() == null) {
            log.warn("无用药入量重算时间范围：recId={}", rec.getId());
            return Optional.empty();
        }

        return Optional.of(new IntakeRefreshPlan(
            pid, deptId, accountId, paramCode, ranges, calcTimeUtc));
    }

    // 共用一组统计日，观察项分组按需在派生事务之前初始化。
    public PreparedIntakeRefresh prepareIntakeRefresh(IntakeRefreshPlan plan) {
        long pid = plan.patientId();
        String deptId = plan.deptId();
        MedicationIntakeTimeRange range = plan.ranges().combined();
        LocalDateTime calcTimeUtc = plan.calcTimeUtc();
        List<StatsDayWindow> days = statsDayWindowResolver
            .getAffectedStatsDayWindows(deptId, range.startUtc(), range.endUtc()).stream()
            .filter(day -> !day.balanceStartUtc().isAfter(calcTimeUtc))
            .toList();

        // 用药影响范围包含末端，先转换为半开区间，再与已选统计日共同取覆盖范围。
        RecordTimeRange readRange = BalanceQuery.coveringRange(
            new RecordTimeRange(range.startUtc(), afterDatabaseTime(range.endUtc())), days);
        List<String> tubeParamCodes = patientDrainageReader.listParamCodes(
            pid, readRange.startUtc(), readRange.endExclusiveUtc());
        List<MonitoringGroupBetaPB> groups = patientMonMetaService.listPatientMonitoringGroups(
            pid, deptId, MonEnums.GROUP_TYPE_BALANCE, tubeParamCodes, plan.accountId());
        IntakeRefreshPB.Builder refresh = IntakeRefreshPB.newBuilder()
            .setPatientId(pid).setDeptId(deptId).setAccountId(plan.accountId())
            .setStartTimeIso8601(TimeUtils.toIso8601StringWithNanos(range.startUtc(), "UTC"))
            .setEndTimeIso8601(TimeUtils.toIso8601StringWithNanos(range.endUtc(), "UTC"))
            .addAllGroups(groups);
        if (!StrUtils.isBlank(plan.monitoringParamCode())) {
            refresh.setMonitoringParamCode(plan.monitoringParamCode());
        }
        return new PreparedIntakeRefresh(refresh.build(), days, readRange);
    }

    // PostgreSQL 的时间存储精度为微秒，半开上界须包含计算时点已发生的实际动作。
    private static LocalDateTime afterDatabaseTime(LocalDateTime time) {
        return time.truncatedTo(ChronoUnit.MICROS).plus(1, ChronoUnit.MICROS);
    }

    // 患者用药事务内清除旧贡献，并从最新执行数据重建入量和汇总。
    @Transactional(propagation = Propagation.MANDATORY)
    public void refreshIntake(PreparedIntakeRefresh prepared, LocalDateTime calcTimeUtc) {
        IntakeRefreshPB refresh = prepared.refresh();
        String monitoringParamCode = refresh.getMonitoringParamCode();
        if (StrUtils.isBlank(monitoringParamCode)) return;

        LocalDateTime startUtc = TimeUtils.fromIso8601String(refresh.getStartTimeIso8601(), "UTC");
        LocalDateTime endUtc = TimeUtils.fromIso8601String(refresh.getEndTimeIso8601(), "UTC");
        if (startUtc == null || endUtc == null || startUtc.isAfter(endUtc)) {
            throw new IllegalArgumentException("无效的用药入量重算时间范围");
        }
        long pid = refresh.getPatientId();
        String accountId = refresh.getAccountId();
        recordWriter.deleteMedicationRecords(
            pid, monitoringParamCode, startUtc, endUtc.truncatedTo(ChronoUnit.MICROS), accountId);
        // 日期计划在事务外准备，锁内使用最新时点重算这些窗口。
        LocalDateTime cutoffExclusive = afterDatabaseTime(calcTimeUtc);
        RecordTimeRange range = prepared.readRange();
        if (cutoffExclusive.isBefore(range.endExclusiveUtc())) {
            range = new RecordTimeRange(range.startUtc(), cutoffExclusive);
        }
        intakeService.rebuildMedicationIntake(
            pid, refresh.getDeptId(), range, calcTimeUtc, accountId);
        patMonService.rebuildBalanceStatsForMedication(pid, refresh.getDeptId(), range,
            prepared.days(), refresh.getGroupsList(), accountId);
    }

    public record IntakeRefreshPlan(
        long patientId, String deptId, String accountId, String monitoringParamCode,
        MedicationIntakeTimeRange.AffectedRanges ranges, LocalDateTime calcTimeUtc
    ) {}

    public record PreparedIntakeRefresh(
        IntakeRefreshPB refresh, List<StatsDayWindow> days, RecordTimeRange readRange
    ) {}

    private final MedicationIntakeService intakeService;
    private final StatsDayWindowResolver statsDayWindowResolver;
    private final PatientMonMetaService patientMonMetaService;
    private final PatientMonitoringService patMonService;
    private final PatientRecordWriter recordWriter;
    private final PatientDrainageReader patientDrainageReader;
    private final AdministrationReader administrationReader;
}
