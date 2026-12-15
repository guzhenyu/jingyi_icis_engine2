package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.EntityManager;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.DeptSystemSettings;
import com.jingyicare.jingyi_icis_engine.entity.settings.DeptSystemSettingsId;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@Transactional
class MedicationBalanceExclusionReaderTests extends TestsBase {
    @BeforeEach
    void setUpPatient() {
        em.persist(new RbacDepartment(DEPT, DEPT));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            29384L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT);
        patient.setId(null);
        em.persist(patient);
        pid = patient.getId();
        group = MedicationOrderGroup.builder()
            .patientId(pid).hisPatientId(patient.getHisPatientId())
            .deptId(DEPT).groupId("history").orderType("西药").status("已审核")
            .orderTime(TIME).planTime(TIME).orderValidity(0).orderDurationType(1)
            .freqCode(MedicationOrderEnums.ONCE_CODE_DEFAULT).superseded(true)
            .administrationRouteCode("iv").administrationRouteName("静脉").createdAt(TIME)
            .build();
        em.persist(group);
    }

    @Test
    void frozenDecisionsWinAndOnlyLegacyExecutionsLoadTheBaselineOnce() {
        MedOrderGroupSettingsPB.Builder settings = MedOrderGroupSettingsPB.newBuilder()
            .addMedicationNamesExcludedFromBalanceIn("新名单");
        settings.getLegacyBalanceExclusionsBuilder().addMedicationName(" 旧名单 ");
        em.persist(DeptSystemSettings.builder()
            .id(new DeptSystemSettingsId(DEPT, SettingsStore.GET_MEDICAL_ORDER_SETTINGS))
            .settingsPb(ProtoUtils.encodeMedOrderGroupSettings(settings.build()))
            .modifiedBy("admin").modifiedAt(TIME).build());

        MedicationExecutionDayEntryPB included = entry(execution(false), "旧名单");
        MedicationExecutionRecord running = execution(true);
        running.setEndTime(null);
        MedicationExecutionDayEntryPB excluded = entry(running, "其他");
        MedicationExecutionDayEntryPB legacy = entry(execution(null), " 旧名单");
        List<MedicationExecutionDayEntryPB> all = List.of(
            included, excluded, legacy, legacy, entry(execution(null), "新名单"),
            entry(execution(null), "旧名单", "其他"), entry(execution(null), "旧名单2"),
            entry(execution(null)));
        em.flush();
        em.clear();

        Statistics sql = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean enabled = sql.isStatisticsEnabled();
        sql.setStatisticsEnabled(true);
        try {
            long before = sql.getPrepareStatementCount();
            assertThat(reader.excludedExecutionIds(pid, DEPT, List.of())).isEmpty();
            assertThat(sql.getPrepareStatementCount()).isEqualTo(before);
            assertThat(reader.excludedExecutionIds(pid, DEPT, List.of(included, excluded)))
                .containsExactly(excluded.getExecutionId());
            assertThat(sql.getPrepareStatementCount() - before).isEqualTo(1);
            assertThat(reader.excludedExecutionIds(pid, DEPT, all))
                .containsExactlyInAnyOrder(excluded.getExecutionId(), legacy.getExecutionId());
            assertThat(sql.getPrepareStatementCount() - before).isEqualTo(3);
        } finally {
            sql.setStatisticsEnabled(enabled);
        }
        assertThat(em.find(MedicationExecutionRecord.class, legacy.getExecutionId())
            .getExcludedFromBalanceIn()).isNull();
    }

    @Test
    void legacyActionAloneIdentifiesAnExecutionUntilWithdrawn() {
        MedicationExecutionRecord record = execution(true);
        record.setStartTime(null);
        record.setEndTime(null);
        MedicationExecutionDayEntryPB entry = entry(record);
        assertRejected(entry);
        MedicationExecutionAction action = MedicationExecutionAction.builder()
            .medicationExecutionRecordId(record.getId()).createAccountId("admin").createdAt(TIME)
            .actionType(MedicationOrderEnums.ACTION_TYPE_COMPLETE).isDeleted(false).build();
        em.persist(action);
        assertThat(reader.excludedExecutionIds(pid, DEPT, List.of(entry)))
            .containsExactly(record.getId());
        action.setIsDeleted(true);
        assertRejected(entry);
    }

    @Test
    void missingDeletedOrMismatchedExecutionsCannotDefaultToIncluded() {
        MedicationExecutionRecord record = execution(false);
        MedicationExecutionDayEntryPB entry = entry(record);
        assertRejected(entry.toBuilder().setOrderGroupId(group.getId() + 1).build());
        assertRejected(entry.toBuilder().setExecutionId(Long.MAX_VALUE).build());
        assertRejected(entry.toBuilder().clearExecutionId().build());
        assertThatThrownBy(() -> reader.excludedExecutionIds(pid, DEPT,
            List.of(entry, entry(record, "另一种药")))).isInstanceOf(IllegalStateException.class);
        record.setIsDeleted(true);
        assertRejected(entry);
        record.setIsDeleted(false);
        record.setPatientId(pid + 1);
        assertRejected(entry);
        record.setPatientId(pid);
        group.setPatientId(pid + 1);
        assertRejected(entry);
    }

    private void assertRejected(MedicationExecutionDayEntryPB entry) {
        em.flush();
        assertThatThrownBy(() -> reader.excludedExecutionIds(pid, DEPT, List.of(entry)))
            .isInstanceOf(IllegalStateException.class);
    }

    private MedicationExecutionRecord execution(Boolean frozen) {
        MedicationExecutionRecord record = MedicationExecutionRecord.builder().patientId(pid)
            .medicationOrderGroupId(group.getId()).hisOrderGroupId(group.getGroupId())
            .planTime(TIME).isDeleted(false).userTouched(true).startTime(TIME).endTime(TIME)
            .excludedFromBalanceIn(frozen).createAccountId("admin").createdAt(TIME).build();
        em.persist(record);
        return record;
    }

    private MedicationExecutionDayEntryPB entry(MedicationExecutionRecord record, String... names) {
        MedicationExecutionDayEntryPB.Builder entry = MedicationExecutionDayEntryPB.newBuilder()
            .setExecutionId(record.getId()).setOrderGroupId(group.getId());
        if (names.length > 0) {
            MedicationDosageGroupPB.Builder dosage = entry.getEffectiveDosageGroupBuilder();
            for (String name : names) dosage.addMd(MedicationDosagePB.newBuilder().setName(name));
        }
        return entry.build();
    }

    private static final String DEPT = "balance_exclusion";
    private static final LocalDateTime TIME = LocalDateTime.of(2025, 1, 5, 7, 0);
    @Autowired private EntityManager em;
    @Autowired private MedicationBalanceExclusionReader reader;
    private long pid;
    private MedicationOrderGroup group;
}
