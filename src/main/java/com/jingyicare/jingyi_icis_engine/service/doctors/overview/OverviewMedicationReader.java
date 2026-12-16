package com.jingyicare.jingyi_icis_engine.service.doctors.overview;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRouteGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MedicationOrderViewPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 从日快照提取实际执行，按医嘱组和科室给药途径批量补齐显示信息。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OverviewMedicationReader {
    public List<MedicationOrderViewPB> orders(OverviewWindow window) {
        List<MedicationExecutionDayEntryPB> records = overview.medications(window).stream()
            .filter(MedicationExecutionDayEntryPB::hasEffectiveDosageGroup).toList();
        if (records.isEmpty()) return List.of();

        List<Long> ids = records.stream().map(MedicationExecutionDayEntryPB::getOrderGroupId)
            .distinct().toList();
        Map<Long, MedicationOrderGroup> orders = new HashMap<>();
        for (MedicationOrderGroup order : orderGroups.findByIds(ids)) {
            if (Objects.equals(order.getPatientId(), window.pid()))
                orders.put(order.getId(), order);
        }
        Set<String> codes = new HashSet<>();
        for (MedicationExecutionDayEntryPB record : records) {
            MedicationOrderGroup order = orders.get(record.getOrderGroupId());
            if (order == null) continue;
            String code = routeCode(record, order);
            if (!code.isBlank()) codes.add(code);
        }
        Map<String, String> groups = groupNames(window.dept(), codes);
        List<MedicationOrderViewPB> result = new ArrayList<>();
        for (MedicationExecutionDayEntryPB record : records) {
            MedicationOrderGroup order = orders.get(record.getOrderGroupId());
            if (order == null) {
                log.warn("未找到对应患者的用药医嘱组 {}，执行 ID {}",
                    record.getOrderGroupId(), record.getExecutionId());
                continue;
            }
            LocalDateTime start = TimeUtils.fromIso8601String(record.getStartTimeIso8601(), "UTC");
            int days = 0;
            if (order.getPlanTime() != null) {
                long hours = Duration.between(order.getPlanTime(), start).toHours();
                days = (int) Math.ceil(hours / 24.0);
            }
            String route = StrUtils.isBlank(record.getAdministrationRouteName())
                ? order.getAdministrationRouteName() : record.getAdministrationRouteName();
            int duration = MedicationOrderEnums.normalizeDurationType(order.getOrderDurationType());
            result.add(MedicationOrderViewPB.newBuilder()
                .setId(record.getExecutionId())
                .setMedicationName(record.getEffectiveDosageGroup().getDisplayName())
                .setIsLongTermOrder(duration == MedicationOrderEnums.DURATION_LONG_TERM)
                .setLastingDays(days)
                .setFrequencyCode(StrUtils.isBlank(order.getFreqCode()) ? "" : order.getFreqCode())
                .setAdministrationRoute(StrUtils.isBlank(route) ? "" : route)
                .setAdministrationRouteGroup(groups.getOrDefault(routeCode(record, order), ""))
                .setIsFinished(!record.getEndTimeIso8601().isEmpty())
                .setActionStartIso8601(TimeUtils.toIso8601String(start, config.getZoneId()))
                .build());
        }
        return result;
    }

    private String routeCode(MedicationExecutionDayEntryPB record, MedicationOrderGroup order) {
        return StrUtils.isBlank(record.getAdministrationRouteCode())
            ? Objects.toString(order.getAdministrationRouteCode(), "")
            : record.getAdministrationRouteCode();
    }

    private Map<String, String> groupNames(String dept, Set<String> codes) {
        if (codes.isEmpty()) return Map.of();
        List<AdministrationRoute> matched = routes.findByDeptIdAndCodeIn(dept, List.copyOf(codes));
        List<Integer> ids = matched.stream().map(AdministrationRoute::getGroupId)
            .filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        Map<Integer, String> names = new HashMap<>();
        for (AdministrationRouteGroup group : routeGroups.findByIdIn(ids))
            names.put(group.getId(), Objects.toString(group.getName(), ""));
        Map<String, String> result = new HashMap<>();
        for (AdministrationRoute route : matched)
            result.put(route.getCode(), names.getOrDefault(route.getGroupId(), ""));
        return result;
    }

    private final Config config;
    private final PatientOverviewReader overview;
    private final MedicationOrderGroupRepository orderGroups;
    private final AdministrationRouteRepository routes;
    private final AdministrationRouteGroupRepository routeGroups;
}
