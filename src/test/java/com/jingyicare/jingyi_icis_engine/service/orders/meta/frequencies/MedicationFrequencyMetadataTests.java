package com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationFrequency;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationFrequencyRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.OrderMetaInitializer;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@SpringBootTest(properties = "jingyi.test.postgresql.database-name=medication_frequency_meta_test")
@DirtiesContext
class MedicationFrequencyMetadataTests extends TestsBase {
    @BeforeEach
    void clearFrequencies() {
        repository.deleteAllInBatch();
    }

    @AfterEach
    void clearOrderGroupReferences() {
        orderGroupRepository.deleteAllByIdInBatch(referenceIds);
    }

    @Test
    void rejectsInvalidAddAndUpdateWithoutChangingTheStoredFrequency() {
        MedicationFrequencySpec invalidAdd = validSpec("invalid-add").toBuilder()
            .clearByInterval().build();
        assertThat(command.addFrequency(invalidAdd, "tester").getFirst())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE);
        assertThat(repository.count()).isZero();

        MedicationFrequencySpec valid = validSpec("valid-order");
        Pair<StatusCode, Integer> created = command.addFrequency(valid, "tester");
        assertThat(created.getFirst()).isEqualTo(StatusCode.OK);
        MedicationFrequencySpec persisted = valid.toBuilder().setId(created.getSecond()).build();
        MedicationFrequencySpec invalidUpdate = persisted.toBuilder()
            .setTime(0, MedicationFrequencySpec.Time.newBuilder().setHour(24))
            .build();

        assertThat(command.updateFrequency(invalidUpdate, "tester"))
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE);
        assertThat(reader.findActiveByCode(valid.getCode())).contains(persisted);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void rejectsNegativeIntervalDaysAndAcceptsZeroAndOne(int intervalDays) {
        MedicationFrequencySpec valid = withIntervalDays(validSpec("interval-days"), intervalDays);
        MedicationFrequencySpec negative = withIntervalDays(valid, -1);
        assertThat(command.addFrequency(negative, "tester").getFirst())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE);
        assertThat(repository.count()).isZero();

        Pair<StatusCode, Integer> created = command.addFrequency(valid, "tester");
        assertThat(created.getFirst()).isEqualTo(StatusCode.OK);
        MedicationFrequencySpec persisted = valid.toBuilder().setId(created.getSecond()).build();
        assertThat(reader.findActiveByCode(valid.getCode())).contains(persisted);

        assertThat(command.updateFrequency(withIntervalDays(persisted, -1), "tester"))
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE);
        assertThat(reader.findActiveByCode(valid.getCode())).contains(persisted);

        MedicationFrequencySpec updated = withIntervalDays(persisted, intervalDays == 0 ? 1 : 0);
        assertThat(command.updateFrequency(updated, "tester")).isEqualTo(StatusCode.OK);
        assertThat(reader.findActiveByCode(valid.getCode())).contains(updated);
    }

    @Test
    void protectionRejectsUpdatesAndDeletionEvenWhenOnlyASupersededGroupReferencesTheCode() {
        MedicationFrequencySpec original = createFrequency("referenced");
        saveHistoricalReference(original.getCode());
        MedicationFrequencyCommand protectedCommand = new MedicationFrequencyCommand(
            repository, orderGroupRepository, lockExecutor, true);

        assertThat(protectedCommand.updateFrequency(
            original.toBuilder().setName("修改名称").build(), "tester"))
            .isEqualTo(StatusCode.FREQUENCY_IN_USE);
        assertThat(protectedCommand.updateFrequency(
            original.toBuilder().setCode("renamed").build(), "tester"))
            .isEqualTo(StatusCode.FREQUENCY_IN_USE);
        assertThat(protectedCommand.deleteFrequency(original.getId(), "tester"))
            .isEqualTo(StatusCode.FREQUENCY_IN_USE);
        assertThat(reader.findActiveByCode(original.getCode())).contains(original);
        assertThat(reader.findActiveByCode("renamed")).isEmpty();
    }

    @Test
    void defaultConfigurationAllowsReferencedChangesAndLogsBothOperationsAtErrorLevel() {
        MedicationFrequencySpec original = createFrequency("referenced");
        saveHistoricalReference(original.getCode());
        MedicationFrequencySpec updated = original.toBuilder().setName("修改名称").build();
        Logger logger = (Logger) LoggerFactory.getLogger(MedicationFrequencyCommand.class);
        ListAppender<ILoggingEvent> messages = new ListAppender<>();
        messages.start();
        logger.addAppender(messages);
        try {
            assertThat(command.updateFrequency(updated, "tester")).isEqualTo(StatusCode.OK);
            assertThat(reader.findActiveByCode(original.getCode())).contains(updated);
            assertThat(messages.list).filteredOn(event -> event.getLevel() == Level.ERROR)
                .singleElement().satisfies(event ->
                    assertThat(event.getFormattedMessage())
                        .contains("action=update", "code=" + original.getCode()));

            assertThat(command.deleteFrequency(original.getId(), "tester"))
                .isEqualTo(StatusCode.OK);
            assertThat(repository.findById(original.getId()).orElseThrow().getIsDeleted())
                .isTrue();
            assertThat(messages.list).filteredOn(event -> event.getLevel() == Level.ERROR)
                .hasSize(2).last().satisfies(event ->
                    assertThat(event.getFormattedMessage())
                        .contains("action=delete", "code=" + original.getCode()));
        } finally {
            logger.detachAppender(messages);
            messages.stop();
        }
    }

    @Test
    void protectionAllowsUpdateAndDeletionWithoutAnExactReference() {
        MedicationFrequencySpec original = createFrequency("unused");
        saveHistoricalReference("unused-other");
        saveHistoricalReference("UNUSED");
        MedicationFrequencyCommand protectedCommand = new MedicationFrequencyCommand(
            repository, orderGroupRepository, lockExecutor, true);
        MedicationFrequencySpec updated = original.toBuilder().setName("修改名称").build();

        assertThat(protectedCommand.updateFrequency(updated, "tester")).isEqualTo(StatusCode.OK);
        assertThat(reader.findActiveByCode(original.getCode())).contains(updated);
        assertThat(protectedCommand.deleteFrequency(original.getId(), "tester"))
            .isEqualTo(StatusCode.OK);
        assertThat(reader.findActiveByCode(original.getCode())).isEmpty();
    }

    @Test
    void treatsAnEmptyOrderGroupFrequencyCodeAsUnassigned() {
        MedicationFrequencySpec original = createFrequency("");
        saveHistoricalReference("");
        MedicationFrequencyCommand protectedCommand = new MedicationFrequencyCommand(
            repository, orderGroupRepository, lockExecutor, true);

        assertThat(protectedCommand.deleteFrequency(original.getId(), "tester"))
            .isEqualTo(StatusCode.OK);
    }

    @Test
    void registersHisFrequencyWithoutReplacingKnownOrDeletedCodes() {
        MedicationFrequencySpec known = createFrequency("known");
        MedicationFrequencySpec deleted = createFrequency("deleted");
        assertThat(command.deleteFrequency(deleted.getId(), "tester")).isEqualTo(StatusCode.OK);

        String newCode = "his-unknown";
        lockExecutor.execute(List.of(LockKeys.medicationFrequencies()), () -> {
            command.ensureHisFrequency(" ");
            command.ensureHisFrequency(known.getCode());
            command.ensureHisFrequency(deleted.getCode());
            command.ensureHisFrequency(newCode);
            command.ensureHisFrequency(newCode);
            return null;
        });

        MedicationFrequencySpec registered = reader.findActiveByCode(newCode).orElseThrow();
        assertThat(registered.getName()).isEqualTo(newCode);
        assertThat(registered.getIsOnce()).isTrue();
        assertThat(registered.getTimeList()).isEmpty();
        assertThat(registered.getSupportNursingOrder()).isZero();
        assertThat(reader.lookupFreq(false)).contains(registered);
        assertThat(reader.lookupFreq(true)).doesNotContain(registered);
        assertThat(reader.findSchedulingSpec(newCode)).isEmpty();
        assertThat(reader.findSchedulingSpec(known.getCode())).contains(known);
        assertThat(reader.findActiveByCode(deleted.getCode())).isEmpty();
        assertThat(repository.count()).isEqualTo(3);
        reader.checkIntegrity();
    }

    @Test
    void validatesTheEntireSeedBatchBeforeSaving() {
        MedicationFrequencySpec valid = validSpec("valid-seed");
        MedicationFrequencySpec invalid = validSpec("invalid-seed").toBuilder()
            .setByWeek(MedicationFrequencySpec.ByWeek.newBuilder().addDayOfWeek(4).addDayOfWeek(4))
            .build();

        assertThatThrownBy(() -> command.initializeIfEmpty(List.of(valid, invalid)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(invalid.getCode());
        assertThat(repository.count()).isZero();

        command.initializeIfEmpty(List.of(valid));
        assertThat(reader.findActiveByCode(valid.getCode())).isPresent();
    }

    @Test
    void treatsSoftDeletedRowsAsExistingDataWhenSeeding() {
        MedicationFrequencySpec deletedSpec = validSpec("deleted");
        MedicationFrequency deleted = store(
            deletedSpec.getCode(), deletedSpec.getName(), ProtoUtils.encodeFreqSpec(deletedSpec),
            true);

        command.initializeIfEmpty(List.of(validSpec("seed")));

        assertThat(repository.findAll()).extracting(MedicationFrequency::getId)
            .containsExactly(deleted.getId());
        assertThat(reader.findActiveByCode("deleted")).isEmpty();
        assertThat(reader.findActiveByCode("missing")).isEmpty();
        assertThat(reader.resolveDisplayName("deleted")).isEqualTo("deleted");
        assertThat(reader.resolveDisplayName("missing")).isEqualTo("missing");
        assertThat(reader.resolveDisplayName(" ")).isEmpty();
    }

    @Test
    void restoresMissingLegacyFieldsAndUsesTheDatabaseId() {
        MedicationFrequencySpec legacy = validSpec("legacy").toBuilder()
            .clearCode().clearName().setId(-1).build();
        MedicationFrequency stored = store(
            "legacy", "旧频次", ProtoUtils.encodeFreqSpec(legacy), false);
        MedicationFrequencySpec expected = legacy.toBuilder()
            .setCode(stored.getCode()).setName(stored.getName()).setId(stored.getId()).build();

        assertThat(reader.findActiveByCode(stored.getCode())).contains(expected);
    }

    @Test
    void reportsTheDatabaseRowWhenAnActiveFrequencyCannotBeDecoded() {
        MedicationFrequency stored = store("broken-active", "损坏", "not-base64!", false);

        assertThat(reader.resolveDisplayName(stored.getCode())).isEqualTo(stored.getName());
        assertThatThrownBy(() -> reader.findActiveByCode(stored.getCode()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("id=" + stored.getId())
            .hasMessageContaining("code=" + stored.getCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void startupRejectsDeletedRowsWithMalformedOrInvalidSettings(boolean malformed) {
        MedicationFrequencySpec invalid = withIntervalDays(validSpec("broken-deleted"), -1);
        String encoded = malformed ? "not-base64!" : ProtoUtils.encodeFreqSpec(invalid);
        MedicationFrequency stored = store(invalid.getCode(), invalid.getName(), encoded, true);

        assertThat(reader.findActiveByCode(stored.getCode())).isEmpty();
        assertThatThrownBy(initializer::initialize)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("id=" + stored.getId())
            .hasMessageContaining("code=" + stored.getCode());
    }

    private static MedicationFrequencySpec validSpec(String code) {
        return MedicationFrequencySpec.newBuilder()
            .setCode(code)
            .setName("频次 " + code)
            .setByInterval(MedicationFrequencySpec.ByInterval.newBuilder().setIntervalDays(1))
            .addTime(MedicationFrequencySpec.Time.newBuilder().setHour(8))
            .build();
    }

    private static MedicationFrequencySpec withIntervalDays(
        MedicationFrequencySpec spec, int intervalDays
    ) {
        return spec.toBuilder()
            .setByInterval(MedicationFrequencySpec.ByInterval.newBuilder()
                .setIntervalDays(intervalDays))
            .build();
    }

    private MedicationFrequencySpec createFrequency(String code) {
        MedicationFrequencySpec spec = validSpec(code);
        Pair<StatusCode, Integer> result = command.addFrequency(spec, "tester");
        assertThat(result.getFirst()).isEqualTo(StatusCode.OK);
        return spec.toBuilder().setId(result.getSecond()).build();
    }

    private void saveHistoricalReference(String code) {
        LocalDateTime time = LocalDateTime.of(2025, 1, 1, 8, 0);
        MedicationOrderGroup group = orderGroupRepository.save(MedicationOrderGroup.builder()
            .hisPatientId("frequency-metadata-his").patientId(100001L)
            .groupId("frequency-ref-" + code).deptId("frequency-metadata-dept")
            .orderType("西药").status("已审核").orderTime(time).orderDurationType(0)
            .orderValidity(0).superseded(true)
            .freqCode(code).planTime(time).createdAt(time)
            .administrationRouteCode("test-route").administrationRouteName("测试途径").build());
        referenceIds.add(group.getId());
    }

    private MedicationFrequency store(String code, String name, String encoded, boolean deleted) {
        return repository.save(MedicationFrequency.builder()
            .code(code).name(name).freqSpec(encoded)
            .supportNursingOrder(false).isDeleted(deleted)
            .build());
    }

    @Autowired private MedicationFrequencyCommand command;
    @Autowired private OrderMetaInitializer initializer;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private MedicationOrderGroupRepository orderGroupRepository;
    @Autowired private MedicationFrequencyReader reader;
    @Autowired private MedicationFrequencyRepository repository;
    private final List<Long> referenceIds = new ArrayList<>();
}
