package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.google.protobuf.Message;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import com.jingyicare.jingyi_icis_engine.controller.IcisController;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicalOrder;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddMedCatalogReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddMedCatalogResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteMedCatalogReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.LookupMedCatalogReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.LookupMedCatalogResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateMedCatalogReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationCatalogRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@SpringBootTest(properties = "jingyi.test.postgresql.database-name=medication_catalog_test")
@DirtiesContext
class MedicationCatalogTests extends TestsBase {
    @BeforeEach
    void prepare() {
        jdbc.execute("""
            CREATE UNIQUE INDEX IF NOT EXISTS uq_medication_catalog_active_identity
            ON medication_catalog (code, name, spec, company)
            WHERE is_deleted = false AND company IS NOT NULL
            """);
        jdbc.execute("""
            CREATE UNIQUE INDEX IF NOT EXISTS uq_medication_catalog_active_identity_no_company
            ON medication_catalog (code, name, spec)
            WHERE is_deleted = false AND company IS NULL
            """);
        jdbc.update("INSERT INTO rbac_accounts(account_id, account_name) VALUES (?, ?)",
            NURSE, NURSE);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach
    void clearFixtures() {
        SecurityContextHolder.clearContext();
        catalogRepo.deleteAllInBatch();
        jdbc.update("DELETE FROM rbac_accounts WHERE account_id = ?", NURSE);
    }

    @Test
    void onlyAuthenticatedUsersCanAddAndOnlyManagersCanSetCatalogMetadata() throws Exception {
        MedicationPB input = medication("CAT-NURSE").toBuilder()
            .setCompany("  测试厂家  ")
            .setMedicationType(2).setPackageCount(7).setPackageUnit("盒")
            .setShouldCalculateRate(true).setPrice(16.5).build();

        assertThat(add(input).getRt().getCode()).isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        authenticate(NURSE);

        AddMedCatalogResp added = add(input);
        assertThat(added.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(added.getMedication().getId()).isPositive();
        MedicationPB actual = added.getMedication().getMedication();
        assertThat(actual.toBuilder().clearDosage().build()).isEqualTo(
            medication("CAT-NURSE").toBuilder().setCompany("测试厂家").build());
        assertThat(catalogRepo.findById(added.getMedication().getId()).orElseThrow().getCreatedBy())
            .isEqualTo(userQuery.getCurrentAccount().autoAcctId());
        assertThat(update(added.getMedication().getId(), input).getRt().getCode())
            .isEqualTo(StatusCode.PERMISSION_DENIED_VALUE);
        assertThat(delete(added.getMedication().getId()).getRt().getCode())
            .isEqualTo(StatusCode.PERMISSION_DENIED_VALUE);

        authenticate(config.getConfig().getUser().getAdminAccountId());
        MedicationPB managerInput = input.toBuilder()
            .setCode("CAT-MANAGER").setCompany("测试厂家").build();
        AddMedCatalogResp managerAdded = add(managerInput);
        assertThat(managerAdded.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(managerAdded.getMedication().getMedication().toBuilder().clearDosage().build())
            .isEqualTo(managerInput);
    }

    @Test
    void softDeletedKeyStaysHiddenAndCannotBeRecreatedThroughCatalogOrHis() throws Exception {
        authenticate(config.getConfig().getUser().getAdminAccountId());
        MedicationPB input = medication("CAT-DELETED");
        long id = add(input).getMedication().getId();
        assertThat(id).isPositive();

        assertThat(delete(id).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        MedicationCatalog deleted = reader.findById(id).orElseThrow();
        assertThat(deleted.isDeleted()).isTrue();
        assertThat(deleted.getDeletedAt()).isNotNull();
        assertThat(deleted.getDeletedBy()).isEqualTo(userQuery.getCurrentAccount().autoAcctId());
        assertThat(reader.existsDeleted(input.getCode(), input.getName(), input.getSpec(), " "))
            .isTrue();
        assertThat(lookup(input.getCode()).getMedicationList()).isEmpty();
        assertThat(delete(id).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(reader.findById(id).orElseThrow().getDeletedAt())
            .isEqualTo(deleted.getDeletedAt());

        assertThat(update(id, input).getRt().getCode())
            .isEqualTo(StatusCode.MEDICATION_NOT_FOUND_VALUE);
        assertThat(add(input).getRt().getCode())
            .isEqualTo(StatusCode.MEDICATION_CATALOG_DELETED_VALUE);
        long otherId = add(medication("CAT-OTHER")).getMedication().getId();
        assertThat(update(otherId, input).getRt().getCode())
            .isEqualTo(StatusCode.MEDICATION_CATALOG_DELETED_VALUE);
        assertThat(syncHis(hisOrder(input))).isEmpty();
        assertThat(lookup(input.getCode()).getMedicationList()).isEmpty();

        AddMedCatalogResp named = add(input.toBuilder().setCompany("独立厂家").build());
        assertThat(named.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(lookup(input.getCode()).getMedicationList()).containsExactly(
            named.getMedication());
    }

    @Test
    void hisCreatesSeparateUnknownManufacturerAndCountsOnlyCommittedNewRows() throws Exception {
        authenticate(config.getConfig().getUser().getAdminAccountId());
        Counter counter = meterRegistry.get(HIS_INSERT_METRIC).counter();
        double before = counter.count();
        MedicationPB input = medication("CAT-HIS");
        AddMedCatalogResp known = add(input.toBuilder()
            .setCompany("测试厂家").setShouldCalculateRate(true).build());
        assertThat(known.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(counter.count()).isEqualTo(before);

        lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            assertThat(command.ensureHisMedication(hisOrder(input))).contains(false);
            assertThat(counter.count()).isEqualTo(before);
            return null;
        });
        assertThat(counter.count()).isEqualTo(before + 1);
        assertThat(syncHis(hisOrder(input))).contains(false);
        assertThat(counter.count()).isEqualTo(before + 1);

        MedicationCatalog unknown = catalogRepo
            .findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
                input.getCode(), input.getName(), input.getSpec(), null).orElseThrow();
        assertThat(unknown.getCompany()).isNull();
        assertThat(unknown.getDose()).isEqualTo(input.getDose());
        assertThat(unknown.getId()).isNotEqualTo(known.getMedication().getId());
        assertThat(lookup(input.getCode()).getMedicationList()).hasSize(2);
        assertThat(add(input.toBuilder().setCompany("  ").build()).getRt().getCode())
            .isEqualTo(StatusCode.MEDICATION_ALREADY_EXISTS_VALUE);
        assertThat(update(unknown.getId(), input.toBuilder().setShouldCalculateRate(true).build())
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        MedicalOrder repeat = hisOrder(input.toBuilder().setDose(20).build());
        assertThat(syncHis(repeat)).contains(true);
        assertThat(reader.findById(unknown.getId()).orElseThrow().getDose())
            .isEqualTo(input.getDose());
        assertThat(counter.count()).isEqualTo(before + 1);
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO medication_catalog
                (code, name, spec, dose, dose_unit, package_count, package_unit,
                 should_calculate_rate, type, company, price, created_at, confirmed, is_deleted)
            SELECT code, name, spec, dose, dose_unit, package_count, package_unit,
                   should_calculate_rate, type, company, price, created_at, confirmed, is_deleted
            FROM medication_catalog WHERE id = ?
            """, unknown.getId())).isInstanceOf(DuplicateKeyException.class);

        MedicationPB rolledBack = medication("CAT-HIS-ROLLBACK");
        assertThatThrownBy(() -> lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            assertThat(command.ensureHisMedication(hisOrder(rolledBack))).contains(false);
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class).hasMessage("rollback");
        assertThat(lookup(rolledBack.getCode()).getMedicationList()).isEmpty();
        assertThat(counter.count()).isEqualTo(before + 1);
    }

    private AddMedCatalogResp add(MedicationPB medication) throws Exception {
        return ProtoUtils.parseJsonToProto(postJson("addmedcatalog",
            AddMedCatalogReq.newBuilder().setMedication(medication).build()),
            AddMedCatalogResp.newBuilder());
    }

    private GenericResp update(long id, MedicationPB medication) throws Exception {
        return ProtoUtils.parseJsonToProto(postJson("updatemedcatalog",
            UpdateMedCatalogReq.newBuilder().setId(id).setMedication(medication).build()),
            GenericResp.newBuilder());
    }

    private GenericResp delete(long id) throws Exception {
        return ProtoUtils.parseJsonToProto(postJson("deletemedcatalog",
            DeleteMedCatalogReq.newBuilder().setId(id).build()), GenericResp.newBuilder());
    }

    private LookupMedCatalogResp lookup(String query) throws Exception {
        return ProtoUtils.parseJsonToProto(postJson("lookupmedcatalog",
            LookupMedCatalogReq.newBuilder().setQuery(query).build()),
            LookupMedCatalogResp.newBuilder());
    }

    private String postJson(String path, Message request) throws Exception {
        return mvc.perform(post("/api/medication/" + path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(ProtoUtils.protoToJson(request)))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private Optional<Boolean> syncHis(MedicalOrder order) {
        return lockExecutor.execute(
            List.of(LockKeys.medications()), () -> command.ensureHisMedication(order));
    }

    private static MedicationPB medication(String code) {
        return MedicationPB.newBuilder().setCode(code).setName("测试药品")
            .setSpec("100ml:0.9g").setDose(10).setDoseUnit("ml").build();
    }

    private static MedicalOrder hisOrder(MedicationPB medication) {
        return MedicalOrder.builder().orderId(medication.getCode())
            .orderCode(medication.getCode()).orderName(medication.getName())
            .spec(medication.getSpec()).dose(medication.getDose())
            .doseUnit(medication.getDoseUnit()).build();
    }

    private static void authenticate(String account) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(account, null, List.of()));
    }

    private static final String NURSE = "medication-catalog-nurse-test";
    private static final String HIS_INSERT_METRIC = "jingyi_medication_catalog_his_insert_total";
    @Autowired private IcisController controller;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MedicationCatalogRepository catalogRepo;
    @Autowired private MedicationCommand command;
    @Autowired private MedicationReader reader;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private ProtoConfig config;
    @Autowired private UserQuery userQuery;
    private MockMvc mvc;
}
