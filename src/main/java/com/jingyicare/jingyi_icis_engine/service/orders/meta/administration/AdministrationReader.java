package com.jingyicare.jingyi_icis_engine.service.orders.meta.administration;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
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
        TextSearchService textSearchService,
        ProtoConfig protoConfig
    ) {
        this.routeRepository = routeRepository;
        this.routeGroupRepository = routeGroupRepository;
        this.intakeTypeRepository = intakeTypeRepository;
        this.textSearchService = textSearchService;
        this.otherRouteGroupId = protoConfig.getConfig().getMedication().getEnums()
            .getAdministrationRouteGroupOthers().getId();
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
        return routeRepository.findByDeptIdAndCode(deptId, code).map(route -> {
            String groupName = routeGroupRepository.findById(route.getGroupId())
                .map(AdministrationRouteGroup::getName).orElse("");
            String intakeName = intakeTypeRepository.findById(route.getIntakeTypeId())
                .map(IntakeType::getName).orElse("");
            return AdministrationMapper.toAdministrationRoutePB(route, groupName, intakeName);
        });
    }

    public AdministrationRoute findRouteOrDefault(String deptId, String routeCode) {
        return routeRepository.findByDeptIdAndCode(deptId, routeCode)
            .orElseGet(() -> AdministrationMapper.defaultRoute(
                deptId, routeCode, routeCode, otherRouteGroupId));
    }

    public int resolveRouteGroupId(String deptId, String routeCode) {
        return routeRepository.findByDeptIdAndCode(deptId, routeCode)
            .map(AdministrationRoute::getGroupId)
            .filter(routeGroupRepository::existsById)
            .orElse(otherRouteGroupId);
    }

    public Optional<RouteDetails> findRouteDetails(String deptId, String code) {
        return routeRepository.findRouteDetailsByDeptIdAndCode(deptId, code);
    }

    public List<RouteDetails> listRouteDetails(String deptId) {
        return routeRepository.findRouteDetailsByDeptId(deptId);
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
        return intakeTypeRepository.findById(id).map(AdministrationMapper::toIntakeTypePB);
    }

    public boolean hasIntakeTypeForMonitoringParam(String paramCode) {
        return intakeTypeRepository.existsByMonitoringParamCode(paramCode);
    }

    private List<AdministrationRoutePB> listRouteOptions(String deptId) {
        Map<Integer, String> groupNames = namesById(routeGroupRepository.findAll(),
            AdministrationRouteGroup::getId, AdministrationRouteGroup::getName);
        Map<Integer, String> intakeNames = namesById(intakeTypeRepository.findAll(),
            IntakeType::getId, IntakeType::getName);
        List<AdministrationRoute> routes = routeRepository.findByDeptId(deptId);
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
    private final int otherRouteGroupId;
}
