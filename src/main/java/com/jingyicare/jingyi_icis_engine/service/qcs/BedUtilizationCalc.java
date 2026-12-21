package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.patients.BedConfig;
import com.jingyicare.jingyi_icis_engine.entity.patients.BedCount;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientBedHistory;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcBedSharedDayModePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.QcICUBedAvailablePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.QcICUBedUsagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.QcICUBedUtilizationRatioPB;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.bed.BedMetaReader;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@Slf4j
public class BedUtilizationCalc {
    public BedUtilizationCalc(BedMetaReader bedMetaReader, PatientReader patientReader) {
        this.bedMetaReader = bedMetaReader;
        this.patientReader = patientReader;
    }

    public List<QcICUBedUtilizationRatioPB> calcRates(
        String deptId, List<PatientRecord> patients,
        LocalDateTime startUtc, LocalDateTime endUtc, String zoneId
    ) {
        return calcRates(deptId, patients, startUtc, endUtc, zoneId,
            IcuQcBedSharedDayModePB.ICU_QC_BED_SHARED_DAY_MODE_FRACTION);
    }

    public List<QcICUBedUtilizationRatioPB> calcRates(
        String deptId, List<PatientRecord> patients,
        LocalDateTime startUtc, LocalDateTime endUtc, String zoneId,
        IcuQcBedSharedDayModePB bedSharedDayMode
    ) {
        return calcRates(deptId, patients, startUtc, endUtc, zoneId, bedSharedDayMode,
            QcSeries.Mode.MONTH_DETAILS);
    }

    List<QcICUBedUtilizationRatioPB> calcRates(
        String deptId, List<PatientRecord> patients,
        LocalDateTime startUtc, LocalDateTime endUtc, String zoneId,
        IcuQcBedSharedDayModePB bedSharedDayMode, QcSeries.Mode mode
    ) {
        boolean includeDetails = mode != QcSeries.Mode.SUMMARY;
        Map<LocalDateTime, QcICUBedUtilizationRatioPB.Builder> months = new HashMap<>();
        collectAvailable(deptId, startUtc, endUtc, zoneId, includeDetails, /* OUT */ months);
        collectUsage(deptId, patients, startUtc, endUtc, zoneId, bedSharedDayMode,
            mode, /* OUT */ months);

        List<QcICUBedUtilizationRatioPB> rates = new ArrayList<>(months.size());
        for (LocalDateTime month : QcUtils.buildMonthsUtc(startUtc, endUtc, zoneId)) {
            QcICUBedUtilizationRatioPB.Builder rate = months.get(month);
            if (rate != null) {
                rates.add(rate.setMonthIso8601(TimeUtils.toIso8601String(month, zoneId)).build());
            }
        }
        return rates;
    }

    @Transactional
    public Map<LocalDateTime, List<QcICUBedAvailablePB>> calcAvailableBeds(
        String deptId, LocalDateTime startUtc, LocalDateTime endUtc, String zoneId
    ) {
        Map<LocalDateTime, QcICUBedUtilizationRatioPB.Builder> months = new HashMap<>();
        collectAvailable(deptId, startUtc, endUtc, zoneId, true, /* OUT */ months);
        Map<LocalDateTime, List<QcICUBedAvailablePB>> result = new HashMap<>();
        months.forEach((month, rate) -> result.put(month, rate.getAvailableList()));
        return result;
    }

    private void collectAvailable(
        String deptId, LocalDateTime startUtc, LocalDateTime endUtc, String zoneId,
        boolean includeDetails,
        /* OUT */ Map<LocalDateTime, QcICUBedUtilizationRatioPB.Builder> rates
    ) {
        LocalDate start = TimeUtils.getLocalDateTimeFromUtc(startUtc, zoneId).toLocalDate();
        LocalDate end = TimeUtils.getLocalDateTimeFromUtc(endUtc, zoneId).toLocalDate();
        if (start.isBefore(Consts.MIN_TIME.toLocalDate())
            || end.isAfter(Consts.MAX_TIME.toLocalDate()) || !start.isBefore(end)) {
            return;
        }

        // 沿用生效日整日生效的口径，同日多次变更时仅最后一次有非空区间。
        ZoneId zone = ZoneId.of(zoneId);
        List<BedCount> history = bedMetaReader.findBedCountHistory(deptId);
        for (int i = 0; i < history.size(); i++) {
            BedCount change = history.get(i);
            LocalDate from = TimeUtils.getLocalDateTimeFromUtc(
                change.getEffectiveTime(), zoneId).toLocalDate();
            if (!from.isBefore(end)) break;
            if (change.getBedCount() <= 0) continue;
            LocalDate until = i + 1 == history.size() ? end : TimeUtils.getLocalDateTimeFromUtc(
                history.get(i + 1).getEffectiveTime(), zoneId).toLocalDate();
            if (from.isBefore(start)) from = start;
            if (until.isAfter(end)) until = end;
            while (from.isBefore(until)) {
                LocalDate month = from.withDayOfMonth(1);
                LocalDate next = month.plusMonths(1);
                if (next.isAfter(until)) next = until;
                long days = ChronoUnit.DAYS.between(from, next);
                QcICUBedUtilizationRatioPB.Builder rate = rates.computeIfAbsent(
                    TimeUtils.getDayMidnightUtc(month, zone),
                    key -> QcICUBedUtilizationRatioPB.newBuilder());
                long bedDays = days * change.getBedCount();
                rate.setTotalBedDays(rate.getTotalBedDays() + bedDays);
                if (includeDetails) {
                    rate.addAvailable(QcICUBedAvailablePB.newBuilder()
                        .setStartDateIso8601(TimeUtils.toIso8601String(
                            TimeUtils.getDayMidnightUtc(from, zone), zoneId))
                        .setEndDateIso8601(TimeUtils.toIso8601String(
                            TimeUtils.getDayMidnightUtc(next, zone), zoneId))
                        .setBedCount(change.getBedCount()).setBedDays(bedDays));
                }
                from = next;
            }
        }
    }

    @Transactional
    public Map<LocalDateTime, List<QcICUBedUsagePB>> calcBedUsage(
        String deptId, List<PatientRecord> patients,
        LocalDateTime startUtc, LocalDateTime endUtc, String zoneId
    ) {
        return calcBedUsage(deptId, patients, startUtc, endUtc, zoneId,
            IcuQcBedSharedDayModePB.ICU_QC_BED_SHARED_DAY_MODE_FRACTION);
    }

    @Transactional
    public Map<LocalDateTime, List<QcICUBedUsagePB>> calcBedUsage(
        String deptId, List<PatientRecord> patients,
        LocalDateTime startUtc, LocalDateTime endUtc, String zoneId,
        IcuQcBedSharedDayModePB bedSharedDayMode
    ) {
        Map<LocalDateTime, QcICUBedUtilizationRatioPB.Builder> months = new HashMap<>();
        collectUsage(deptId, patients, startUtc, endUtc, zoneId, bedSharedDayMode,
            QcSeries.Mode.MONTH_DETAILS, /* OUT */ months);
        Map<LocalDateTime, List<QcICUBedUsagePB>> result = new HashMap<>();
        months.forEach((month, rate) -> result.put(month, rate.getUsageList()));
        return result;
    }

    static final class InvalidBedMapping extends IllegalStateException {
        InvalidBedMapping(String message) {
            super(message);
        }
    }

    private void collectUsage(
        String deptId, List<PatientRecord> patients,
        LocalDateTime startUtc, LocalDateTime endUtc, String zoneId,
        IcuQcBedSharedDayModePB bedSharedDayMode, QcSeries.Mode mode,
        /* OUT */ Map<LocalDateTime, QcICUBedUtilizationRatioPB.Builder> rates
    ) {
        // 查询边界沿用当地自然日的左闭右开区间，保留换床、入科、出科的实际时刻。
        LocalDateTime start = TimeUtils.getLocalMidnightUtc(startUtc, zoneId);
        LocalDateTime end = TimeUtils.getLocalMidnightUtc(endUtc, zoneId);
        if (patients.isEmpty() || !start.isBefore(end)) return;

        Map<String, String> beds = new HashMap<>();
        for (BedConfig config : bedMetaReader.findActiveBedsByDepartment(deptId)) {
            if (beds.put(config.getHisBedNumber(), config.getDisplayBedNumber()) != null) {
                throw new InvalidBedMapping("同科室 HIS 床号重复，请核对床位配置。");
            }
        }
        Map<Long, List<PatientBedHistory>> changes = patientReader.findBedChanges(
            patients.stream().map(PatientRecord::getId).toList());
        ZoneId zone = ZoneId.of(zoneId);
        Map<LocalDateTime, List<Stay>> months = new HashMap<>();
        for (PatientRecord patient : patients) {
            Long pid = patient.getId();
            LocalDateTime from = patient.getAdmissionTime();
            String bed = beds.get(patient.getHisBedNumber());
            if (from == null || (mode == QcSeries.Mode.MONTH_DETAILS && bed == null)) {
                log.warn("患者 {} 缺少入科时间或床号映射，跳过占用床日计算", pid);
                continue;
            }
            if (from.isBefore(start)) from = start;
            LocalDateTime until = patient.getDischargeTime();
            if (until == null || until.isAfter(end)) until = end;
            if (!from.isBefore(until)) continue;

            // 换床历史按时间升序返回，重返入科前的离科区间不占床。
            for (PatientBedHistory change : changes.getOrDefault(pid, List.of())) {
                LocalDateTime at = change.getSwitchTime();
                if (!at.isAfter(from)) continue;
                if (!PatientEnums.SWITCH_TYPE_READMISSION_ADMIT.equals(change.getSwitchType())) {
                    addStay(patient, change.getDisplayBedNumber(), from,
                        at.isBefore(until) ? at : until, zone, /* OUT */ months);
                }
                from = at;
                if (!from.isBefore(until)) break;
            }
            if (from.isBefore(until)) {
                if (bed == null || bed.isBlank()) {
                    throw new InvalidBedMapping("有占床记录缺少床号映射，请核对历史床位。");
                }
                addStay(patient, bed, from, until, zone, /* OUT */ months);
            }
        }

        months.forEach((month, stays) -> allocate(stays, zoneId, bedSharedDayMode,
            mode != QcSeries.Mode.SUMMARY, /* OUT */ rates.computeIfAbsent(month,
                key -> QcICUBedUtilizationRatioPB.newBuilder())));
    }

    private static void addStay(
        PatientRecord patient, String bed, LocalDateTime startUtc, LocalDateTime endUtc,
        ZoneId zone, /* OUT */ Map<LocalDateTime, List<Stay>> months
    ) {
        if (bed == null || bed.isBlank()) {
            throw new InvalidBedMapping("换床历史缺少显示床号，请核对历史床位。");
        }
        LocalDate day = TimeUtils.getLocalDateTimeFromUtc(startUtc, zone.getId()).toLocalDate();
        LocalDate month = day.withDayOfMonth(1);
        while (startUtc.isBefore(endUtc)) {
            LocalDateTime next = TimeUtils.getDayMidnightUtc(month.plusMonths(1), zone);
            LocalDateTime stop = endUtc.isBefore(next) ? endUtc : next;
            months.computeIfAbsent(TimeUtils.getDayMidnightUtc(month, zone),
                key -> new ArrayList<>()).add(new Stay(bed, patient, startUtc, stop));
            startUtc = stop;
            month = month.plusMonths(1);
        }
    }

    private static void allocate(
        List<Stay> stays, String zoneId, IcuQcBedSharedDayModePB mode,
        boolean includeDetails, /* OUT */ QcICUBedUtilizationRatioPB.Builder rate
    ) {
        if (includeDetails) {
            stays.sort(Comparator.comparing(Stay::bed).thenComparing(Stay::startUtc));
        }

        // 每段已切到一个月内，最多遍历 31 天。同一患者同日回到原床时，
        // 床日记在第一次使用的明细上，后续段保留起止时间但不重复计数。
        Map<BedDay, Map<Long, Integer>> occupants = new HashMap<>();
        for (int i = 0; i < stays.size(); i++) {
            Stay stay = stays.get(i);
            int first = TimeUtils.getLocalDateTimeFromUtc(stay.startUtc(), zoneId).getDayOfMonth();
            int last = TimeUtils.getLocalDateTimeFromUtc(
                stay.endUtc().minusNanos(1), zoneId).getDayOfMonth();
            for (int day = first; day <= last; day++) {
                occupants.computeIfAbsent(new BedDay(stay.bed(), day), key -> new HashMap<>())
                    .putIfAbsent(stay.patient().getId(), i);
            }
        }
        // 从每个床日直接求和，避免以明细中的浮点分摊值反推总床日。
        boolean full = mode == IcuQcBedSharedDayModePB.ICU_QC_BED_SHARED_DAY_MODE_FULL;
        int used = full ? occupants.values().stream().mapToInt(Map::size).sum() : occupants.size();
        rate.setUsedBedDays(used);
        if (!includeDetails) return;

        double[] days = new double[stays.size()];
        for (Map<Long, Integer> patients : occupants.values()) {
            double share = full ? 1 : 1.0 / patients.size();
            for (int index : patients.values()) days[index] += share;
        }

        LocalDateTime latestEnd = null;
        for (int i = 0; i < stays.size(); i++) {
            Stay stay = stays.get(i);
            if (i == 0 || !stay.bed().equals(stays.get(i - 1).bed())) latestEnd = null;
            boolean overlap = latestEnd != null && stay.startUtc().isBefore(latestEnd);
            if (latestEnd == null || stay.endUtc().isAfter(latestEnd)) latestEnd = stay.endUtc();
            rate.addUsage(QcICUBedUsagePB.newBuilder()
                .setDisplayBedNumber(stay.bed())
                .setPatientIcuName(Objects.toString(stay.patient().getIcuName(), ""))
                .setStartDateIso8601(TimeUtils.toIso8601String(stay.startUtc(), zoneId))
                .setEndDateIso8601(TimeUtils.toIso8601String(stay.endUtc(), zoneId))
                .setBedDays((float) days[i])
                .setException(overlap ? "和前面时间有重叠" : "")
                .setPatientId(stay.patient().getId())
                .build());
        }
    }

    private record Stay(
        String bed, PatientRecord patient, LocalDateTime startUtc, LocalDateTime endUtc
    ) {}

    private record BedDay(String bed, int day) {}

    private final BedMetaReader bedMetaReader;
    private final PatientReader patientReader;
}
