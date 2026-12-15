package com.jingyicare.jingyi_icis_engine.service.reports.common;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/**
 * 业务模块通知旧护理单缓存失效的入口。目前使用 patient_nursing_reports，
 * 后续由 patient_snapshots 承接。调用方传入受影响的时间或日期，持久化和失效日期映射由本模块处理。
 */
@Component
public class PatientNursingReportInvalidationService {
    public PatientNursingReportInvalidationService(
        ConfigProtoService protoService,
        StatsDayWindowResolver statsDayWindowResolver,
        PatientNursingReportRepository pnrRepo
    ) {
        this.zone = ZoneId.of(protoService.getConfig().getZoneId());
        this.statsDayWindowResolver = statsDayWindowResolver;
        this.pnrRepo = pnrRepo;
    }

    // 调用入口须先取得患者护理单锁，所有日期的失效更新加入该事务。
    @Transactional(propagation = Propagation.MANDATORY)
    public void updateLatestDataTime(
        Long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc, LocalDateTime calcUtc
    ) {
        if (StrUtils.isBlank(deptId) || startUtc == null || endUtc == null
            || startUtc.isAfter(endUtc)) return;
        Map<LocalDateTime, List<LocalDateTime>> startsByInputUtc =
            statsDayWindowResolver.resolveBalanceStartsUtc(deptId, List.of(startUtc, endUtc));
        List<LocalDateTime> startsUtc = new ArrayList<>();
        startsUtc.addAll(startsByInputUtc.values().stream().flatMap(List::stream).toList());

        List<LocalDateTime> starts = startsByInputUtc.getOrDefault(startUtc, List.of());
        if (starts.isEmpty()) {
            startsUtc.addAll(getFallbackReportMidnightsUtc(startUtc));
        }
        List<LocalDateTime> ends = startsByInputUtc.getOrDefault(endUtc, List.of());
        if (ends.isEmpty()) {
            startsUtc.addAll(getFallbackReportMidnightsUtc(endUtc));
        }
        startsUtc.sort(Comparator.naturalOrder());

        LocalDateTime firstMidnightUtc =
            TimeUtils.getLocalMidnightUtc(startsUtc.getFirst(), zone.getId());
        LocalDateTime lastMidnightUtc =
            TimeUtils.getLocalMidnightUtc(startsUtc.getLast(), zone.getId());
        List<PatientNursingReport> reportsToUpdate = pnrRepo
            .findByPidAndEffectiveTimeMidnightBetween(pid, firstMidnightUtc, lastMidnightUtc);
        for (PatientNursingReport report : reportsToUpdate) {
            report.setLatestDataTime(calcUtc);
        }
        pnrRepo.saveAll(reportsToUpdate);
    }

    // 护理单的普通观察包含结束整点，出入量包含开始整点。
    // 同一条实记可被不同分组使用，按两种窗口的并集批量更新已有缓存。
    @Transactional(propagation = Propagation.MANDATORY)
    public void invalidateMonitoringTimes(
        long pid, String deptId, List<LocalDateTime> times, LocalDateTime now
    ) {
        if (StrUtils.isBlank(deptId) || times.isEmpty()) return;
        Set<LocalDateTime> boundaries = new LinkedHashSet<>();
        for (LocalDateTime time : times) {
            boundaries.add(time);
            boundaries.add(time.minusNanos(1));
        }
        Map<LocalDateTime, List<LocalDateTime>> starts =
            statsDayWindowResolver.resolveBalanceStartsUtc(deptId, List.copyOf(boundaries));
        Set<LocalDateTime> days = new LinkedHashSet<>();
        starts.forEach((time, windows) -> {
            if (windows.isEmpty()) {
                days.addAll(getFallbackReportMidnightsUtc(time));
            } else {
                for (LocalDateTime start : windows) {
                    days.add(TimeUtils.getLocalMidnightUtc(start, zone.getId()));
                }
            }
        });
        invalidateDays(pid, days, now);
    }

    // 按已确定的统计日更新已有护理单，调用方须持有患者护理单锁。
    @Transactional(propagation = Propagation.MANDATORY)
    public void invalidateDays(
        long pid, Collection<LocalDateTime> dayMidnightsUtc, LocalDateTime calcUtc
    ) {
        if (dayMidnightsUtc.isEmpty()) return;
        pnrRepo.updateLatestDataTimeForDays(pid, dayMidnightsUtc, calcUtc);
    }

    private List<LocalDateTime> getFallbackReportMidnightsUtc(LocalDateTime inputUtc) {
        LocalDate day = TimeUtils.getLocalDateTimeFromUtc(inputUtc, zone.getId()).toLocalDate();
        return List.of(
            TimeUtils.getDayMidnightUtc(day.minusDays(1), zone),
            TimeUtils.getDayMidnightUtc(day, zone)
        );
    }

    private final ZoneId zone;
    private final StatsDayWindowResolver statsDayWindowResolver;
    private final PatientNursingReportRepository pnrRepo;
}
