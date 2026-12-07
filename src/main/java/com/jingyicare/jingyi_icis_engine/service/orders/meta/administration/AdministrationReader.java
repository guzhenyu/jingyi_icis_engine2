package com.jingyicare.jingyi_icis_engine.service.orders.meta.administration;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRouteGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.IntakeType;
import com.jingyicare.jingyi_icis_engine.entity.medications.RouteDetails;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.AdministrationRoutePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.IntakeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.IntakeTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.search.SearchField;
import com.jingyicare.jingyi_icis_engine.service.search.SearchMatch;
import com.jingyicare.jingyi_icis_engine.service.search.SearchOptions;
import com.jingyicare.jingyi_icis_engine.service.search.TextSearchService;

@Service
@Transactional(readOnly = true)
public class AdministrationReader {
    public AdministrationReader(
        AdministrationRouteRepository routeRepository,
        AdministrationRouteGroupRepository routeGroupRepository,
        IntakeTypeRepository intakeTypeRepository,
        TextSearchService textSearchService
    ) {
        this.routeRepository = routeRepository;
        this.routeGroupRepository = routeGroupRepository;
        this.intakeTypeRepository = intakeTypeRepository;
        this.textSearchService = textSearchService;
    }

    public List<AdministrationRoutePB> lookupRoute(String deptId, String query) {
        String keyword = query == null ? "" : query.toLowerCase();
        return listRouteOptions(deptId).stream()
            .filter(route -> keyword.isEmpty()
                || route.getCode().toLowerCase().contains(keyword)
                || route.getName().toLowerCase().contains(keyword)
                || route.getNameInitials().contains(keyword))
            .sorted(ROUTE_ORDER)
            .toList();
    }

    public Optional<AdministrationRoutePB> findRoute(String deptId, String code) {
        return findConfiguredRoute(deptId, code).map(route -> {
            String groupName = routeGroupRepository.findById(route.getGroupId())
                .map(AdministrationRouteGroup::getName).orElse("");
            String intakeName = findConfiguredIntakeType(route.getIntakeTypeId())
                .map(IntakeType::getName).orElse("");
            return AdministrationMapper.toAdministrationRoutePB(route, groupName, intakeName);
        });
    }

    // 直接读取已维护的科室途径，保留历史记录使用的无效途径。
    public Optional<AdministrationRoute> findConfiguredRoute(String deptId, String code) {
        return routeRepository.findByDeptIdAndCode(deptId, code);
    }

    public List<AdministrationRoute> listConfiguredRoutes(String deptId) {
        return routeRepository.findByDeptId(deptId);
    }

    public List<AdministrationRoute> listConfiguredRoutes(String deptId, Set<String> codes) {
        if (codes.isEmpty()) return List.of();
        return routeRepository.findByDeptIdAndCodeIn(deptId, new ArrayList<>(codes));
    }

    public AdministrationRoute findRouteOrDefault(String deptId, String routeCode) {
        return findConfiguredRoute(deptId, routeCode)
            .orElseGet(() -> AdministrationMapper.defaultRoute(deptId, routeCode, routeCode));
    }

    public int resolveRouteGroupId(String deptId, String routeCode) {
        return findConfiguredRoute(deptId, routeCode)
            .map(AdministrationRoute::getGroupId)
            .filter(routeGroupRepository::existsById)
            .orElse(MedicationOrderEnums.ADMINISTRATION_ROUTE_GROUP_OTHERS);
    }

    public Optional<RouteDetails> findRouteDetails(String deptId, String code) {
        return routeRepository.findRouteDetailsByDeptIdAndCode(deptId, code);
    }

    public List<RouteDetails> listRouteDetails(String deptId) {
        return routeRepository.findRouteDetailsByDeptId(deptId);
    }

    public Map<String, RouteDetails> indexRouteDetailsByCode(String deptId) {
        return listRouteDetails(deptId).stream()
            .collect(Collectors.toMap(RouteDetails::getCode, Function.identity()));
    }

    public List<AdministrationRoutePB> searchRoutes(String deptId, String keyword, int limit) {
        if (limit <= 0) return List.of();

        return listRouteOptions(deptId).stream()
            .map(route -> new MatchedRoute(route, textSearchService.match(keyword, List.of(
                SearchField.literal(route.getCode()), SearchField.pinyin(route.getName())
            ), SearchOptions.standard())))
            .filter(result -> result.match().matched())
            .sorted(Comparator
                .comparingInt((MatchedRoute result) -> result.match().type().priority())
                .thenComparingInt(result -> result.match().fieldIndex())
                .thenComparing(MatchedRoute::route, ROUTE_ORDER))
            .limit(limit)
            .map(MatchedRoute::route)
            .toList();
    }

    public List<EnumValue> listRouteGroups() {
        return routeGroupRepository.findAll().stream()
            .map(AdministrationMapper::toRouteGroupPB)
            .sorted(Comparator.comparingInt(EnumValue::getId))
            .toList();
    }

    public Map<Integer, String> listRouteGroupNames() {
        Map<Integer, String> names = new HashMap<>();
        for (AdministrationRouteGroup group : routeGroupRepository.findAll()) {
            names.put(group.getId(), group.getName());
        }
        return names;
    }

    public Optional<EnumValue> findRouteGroup(int id) {
        return routeGroupRepository.findById(id).map(AdministrationMapper::toRouteGroupPB);
    }

    public List<IntakeTypePB> listIntakeTypes() {
        return intakeTypeRepository.findAll().stream()
            .map(AdministrationMapper::toIntakeTypePB)
            .sorted(Comparator.comparingInt(IntakeTypePB::getId))
            .toList();
    }

    public Optional<IntakeTypePB> findIntakeType(int id) {
        return findConfiguredIntakeType(id).map(AdministrationMapper::toIntakeTypePB);
    }

    public Optional<IntakeType> findConfiguredIntakeType(Integer id) {
        return intakeTypeRepository.findById(id);
    }

    public boolean hasIntakeTypeForMonitoringParam(String paramCode) {
        return intakeTypeRepository.existsByMonitoringParamCode(paramCode);
    }

    private List<AdministrationRoutePB> listRouteOptions(String deptId) {
        Map<Integer, String> groupNames = namesById(routeGroupRepository.findAll(),
            AdministrationRouteGroup::getId, AdministrationRouteGroup::getName);
        Map<Integer, String> intakeNames = namesById(intakeTypeRepository.findAll(),
            IntakeType::getId, IntakeType::getName);
        List<AdministrationRoute> routes = listConfiguredRoutes(deptId);
        return routes.stream()
            .map(route -> AdministrationMapper.toAdministrationRoutePB(
                route, groupNames.getOrDefault(route.getGroupId(), ""),
                intakeNames.getOrDefault(route.getIntakeTypeId(), "")))
            .toList();
    }

    private static <T> Map<Integer, String> namesById(
        List<T> rows, Function<T, Integer> getId, Function<T, String> getName
    ) {
        return rows.stream().collect(Collectors.toMap(getId,
            row -> Optional.ofNullable(getName.apply(row)).orElse("")));
    }

    private record MatchedRoute(AdministrationRoutePB route, SearchMatch match) {}

    private static final Comparator<AdministrationRoutePB> ROUTE_ORDER = Comparator
        .comparingInt((AdministrationRoutePB route) -> route.getIntakeTypeId() == 0
            ? Integer.MAX_VALUE : route.getIntakeTypeId())
        .thenComparing(AdministrationRoutePB::getCode);

    private final AdministrationRouteRepository routeRepository;
    private final AdministrationRouteGroupRepository routeGroupRepository;
    private final IntakeTypeRepository intakeTypeRepository;
    private final TextSearchService textSearchService;
}
