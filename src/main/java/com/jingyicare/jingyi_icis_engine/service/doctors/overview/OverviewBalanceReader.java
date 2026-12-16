package com.jingyicare.jingyi_icis_engine.service.doctors.overview;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientTargetDailyBalance;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DailyBalancePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.TargetBalanceInfoPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientTargetDailyBalanceRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.DailyBalanceReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

@Service
@RequiredArgsConstructor
public class OverviewBalanceReader {
    /** 日统计按请求两端所在班次日的当地午夜查询，目标列表按原时刻查询。 */
    public List<DailyBalancePB> daily(OverviewWindow window) {
        ShiftSettingsPB shifts = settings.getShiftSettingsPB(window.dept());
        if (shifts == null || shifts.getShiftCount() == 0)
            throw new OverviewRequestException(StatusCode.NO_SHIFT_SETTING);
        if (!TimeUtils.isValidHour(shifts.getShift(0).getDefaultShift().getStartHour()))
            throw new OverviewRequestException(StatusCode.INVALID_SHIFT_TIME);
        String zone = config.getZoneId();
        LocalDateTime from = ShiftDayResolver.getShiftDayLocalMidnightAsUtc(
            shifts, window.start(), zone);
        LocalDateTime to = ShiftDayResolver.getShiftDayLocalMidnightAsUtc(
            shifts, window.end(), zone);
        Pair<StatusCode, List<DailyBalancePB>> result = dailyBalances.getDailyBalanceStats(
            window.pid(), window.dept(), from, to);
        if (result.getFirst() != StatusCode.OK)
            throw new OverviewRequestException(result.getFirst());
        return result.getSecond();
    }

    public List<TargetBalanceInfoPB> targets(OverviewWindow window) {
        MonitoringParamPB param = metadata.getMonitoringParam(
            window.dept(), MonEnums.NET_HOURLY_NET_CODE);
        if (param == null)
            throw new OverviewRequestException(StatusCode.MONITORING_PARAM_CODE_NOT_EXIST);
        ValueMetaPB meta = param.getValueMeta();
        return targets.findByPidAndShiftStartTimeBetweenAndIsDeletedFalse(
            window.pid(), window.start(), window.end()).stream()
            .sorted(Comparator.comparing(PatientTargetDailyBalance::getShiftStartTime))
            .map(target -> {
                float ml = target.getTargetBalanceMl().floatValue();
                return TargetBalanceInfoPB.newBuilder().setId(target.getId())
                    .setTargetBalanceMl(ml)
                    .setTargetBalanceStr(ValueMetaUtils.getValueStrWithUnit(
                        ValueMetaUtils.convertFloatTo(ml, meta), meta))
                    .setRecordedBy(Objects.toString(target.getModifiedByAccountName(), ""))
                    .setShiftStartIso8601(TimeUtils.toIso8601String(
                        target.getShiftStartTime(), config.getZoneId()))
                    .build();
            }).toList();
    }

    private final Config config;
    private final SettingsStore settings;
    private final DailyBalanceReader dailyBalances;
    private final DeptMonMetaReader metadata;
    private final PatientTargetDailyBalanceRepository targets;
}
