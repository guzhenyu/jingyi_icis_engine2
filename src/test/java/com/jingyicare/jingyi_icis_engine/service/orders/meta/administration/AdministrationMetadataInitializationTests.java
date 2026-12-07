package com.jingyicare.jingyi_icis_engine.service.orders.meta.administration;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.IllegalTransactionStateException;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.RouteDetails;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationOrderLabelConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.OrderMetaInitializer;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

@SpringBootTest(properties = "jingyi.test.postgresql.database-name=administration_meta_test")
@DirtiesContext
class AdministrationMetadataInitializationTests extends TestsBase {
    @BeforeEach
    void clearRouteGroups() {
        routeGroupRepository.deleteAllInBatch();
    }

    @AfterEach
    void clearRouteFixtures() {
        routeRepository.deleteAllInBatch(routeRepository.findByDeptId(ROUTE_TEST_DEPT));
    }

    @Test
    void seedsConfiguredRouteGroupsWhenTableIsEmpty() {
        initializer.initialize();

        assertThat(reader.listRouteGroups())
            .extracting(EnumValue::getId, EnumValue::getName)
            .containsExactlyInAnyOrderElementsOf(configuredGroups().stream()
                .map(group -> tuple(group.getId(), group.getName()))
                .toList());
        for (EnumValue group : configuredGroups()) {
            assertThat(command.deleteRouteGroup(group.getId(), "tester"))
                .isEqualTo(StatusCode.ROUTE_GROUP_IN_USE);
        }
    }

    @Test
    void keepsRenamedBuiltInGroupsAndAdditionalGroups() {
        initializer.initialize();
        EnumValue renamed = EnumValue.newBuilder()
            .setId(configuredGroups().getFirst().getId()).setName("院内分组").build();
        EnumValue additional = EnumValue.newBuilder()
            .setId(CUSTOM_GROUP_ID).setName("自定义分组").build();
        assertThat(command.updateRouteGroup(renamed, "tester")).isEqualTo(StatusCode.OK);
        assertThat(command.addRouteGroup(additional, "tester")).isEqualTo(StatusCode.OK);
        List<EnumValue> saved = reader.listRouteGroups();

        initializer.initialize();

        assertThat(reader.listRouteGroups()).containsExactlyElementsOf(saved)
            .contains(renamed, additional);
        assertThat(reader.listRouteGroupNames()).containsEntry(renamed.getId(), renamed.getName());
    }

    @Test
    void rejectsMissingBuiltInIdEvenWhenAnAdditionalGroupKeepsTheSameCount() {
        initializer.initialize();
        List<EnumValue> defaults = configuredGroups();
        int missingId = defaults.getFirst().getId();
        routeGroupRepository.deleteById(missingId);
        EnumValue additional = EnumValue.newBuilder()
            .setId(CUSTOM_GROUP_ID).setName("自定义分组").build();
        assertThat(command.addRouteGroup(additional, "tester")).isEqualTo(StatusCode.OK);
        List<EnumValue> saved = reader.listRouteGroups();
        assertThat(saved).hasSize(defaults.size());

        assertThatThrownBy(initializer::initialize)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("缺少内置给药途径分组 ID [" + missingId + "]");
        assertThat(reader.listRouteGroups()).containsExactlyElementsOf(saved);
        assertThat(reader.findRouteGroup(missingId)).isEmpty();
    }

    @Test
    void readsAnUnknownRouteWithDefaultsWithoutInsertingIt() {
        String code = "missing-route";

        AdministrationRoute route = reader.findRouteOrDefault(ROUTE_TEST_DEPT, code);

        assertThat(route.getId()).isNull();
        assertDefaultRoute(route, code, code);
        assertThat(reader.findConfiguredRoute(ROUTE_TEST_DEPT, code)).isEmpty();
        assertThat(reader.resolveRouteGroupId(ROUTE_TEST_DEPT, code))
            .isEqualTo(route.getGroupId());
        assertThat(routeRepository.findByDeptIdAndCode(ROUTE_TEST_DEPT, code)).isEmpty();
    }

    @Test
    void insertsAMissingRouteAndPreservesAnExistingRoute() {
        initializer.initialize();
        AdministrationRoute existing = routeRepository.save(AdministrationRoute.builder()
            .deptId(ROUTE_TEST_DEPT).code("configured-route").name("院内途径")
            .isContinuous(true).groupId(configuredGroups().getFirst().getId())
            .intakeTypeId(0).isValid(false).build());
        String code = "created-route";

        lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            command.ensureRouteExists(ROUTE_TEST_DEPT, code, "新增途径");
            command.ensureRouteExists(ROUTE_TEST_DEPT, existing.getCode(), "HIS 途径名称");
            return null;
        });

        AdministrationRoute created =
            routeRepository.findByDeptIdAndCode(ROUTE_TEST_DEPT, code).orElseThrow();
        assertThat(created.getId()).isNotNull();
        assertDefaultRoute(created, code, "新增途径");
        assertThat(reader.findRouteOrDefault(ROUTE_TEST_DEPT, existing.getCode()))
            .isEqualTo(existing);
        assertThat(reader.findConfiguredRoute(ROUTE_TEST_DEPT, existing.getCode()))
            .contains(existing);
        assertThat(reader.listConfiguredRoutes(ROUTE_TEST_DEPT))
            .containsExactlyInAnyOrder(existing, created);
        assertThat(reader.listConfiguredRoutes(ROUTE_TEST_DEPT, Set.of(existing.getCode())))
            .containsExactly(existing);
        assertThat(reader.listConfiguredRoutes(ROUTE_TEST_DEPT, Set.of())).isEmpty();
        Map<String, RouteDetails> details = reader.indexRouteDetailsByCode(ROUTE_TEST_DEPT);
        assertThat(details).containsOnlyKeys(existing.getCode(), code);
        assertThat(details.get(existing.getCode()).getIsContinuous()).isTrue();
    }

    @Test
    void routeInsertionRequiresAndRollsBackWithTheExistingTransaction() {
        String code = "rollback-route";

        assertThatThrownBy(() -> command.ensureRouteExists(ROUTE_TEST_DEPT, code, code))
            .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() ->
            lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
                command.ensureRouteExists(ROUTE_TEST_DEPT, code, code);
                assertThat(routeRepository.findByDeptIdAndCode(ROUTE_TEST_DEPT, code)).isPresent();
                throw new IllegalStateException("rollback");
            })).isInstanceOf(IllegalStateException.class).hasMessage("rollback");
        assertThat(routeRepository.findByDeptIdAndCode(ROUTE_TEST_DEPT, code)).isEmpty();
    }

    private void assertDefaultRoute(AdministrationRoute route, String code, String name) {
        assertThat(route.getDeptId()).isEqualTo(ROUTE_TEST_DEPT);
        assertThat(route.getCode()).isEqualTo(code);
        assertThat(route.getName()).isEqualTo(name);
        assertThat(route.getGroupId()).isEqualTo(ADMINISTRATION_ROUTE_GROUP_OTHERS);
        assertThat(route.getIntakeTypeId()).isZero();
        assertThat(route.getIsContinuous()).isFalse();
        assertThat(route.getIsValid()).isTrue();
    }

    private List<EnumValue> configuredGroups() {
        MedicationOrderLabelConfigPB labels = protoConfig.getConfig().getMedication()
            .getEnums().getOrderLabels();
        return List.of(
            EnumValue.newBuilder().setId(ADMINISTRATION_ROUTE_GROUP_INFUSION_PUMP)
                .setName(labels.getAdministrationRouteGroupInfusionPumpTxt()).build(),
            EnumValue.newBuilder().setId(ADMINISTRATION_ROUTE_GROUP_INTRAVENOUS_DRIP)
                .setName(labels.getAdministrationRouteGroupIntravenousDripTxt()).build(),
            EnumValue.newBuilder().setId(ADMINISTRATION_ROUTE_GROUP_INTRAVENOUS_PUSH)
                .setName(labels.getAdministrationRouteGroupIntravenousPushTxt()).build(),
            EnumValue.newBuilder().setId(ADMINISTRATION_ROUTE_GROUP_ENTERAL)
                .setName(labels.getAdministrationRouteGroupEnteralTxt()).build(),
            EnumValue.newBuilder().setId(ADMINISTRATION_ROUTE_GROUP_OTHERS)
                .setName(labels.getAdministrationRouteGroupOthersTxt()).build());
    }

    private static final int CUSTOM_GROUP_ID = 10000;
    private static final String ROUTE_TEST_DEPT = "administration-route-test";
    @Autowired private AdministrationCommand command;
    @Autowired private OrderMetaInitializer initializer;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private ProtoConfig protoConfig;
    @Autowired private AdministrationReader reader;
    @Autowired private AdministrationRouteGroupRepository routeGroupRepository;
    @Autowired private AdministrationRouteRepository routeRepository;
}
