package com.jingyicare.jingyi_icis_engine.service.orders.medication.group;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderRules;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.*;
import com.jingyicare.jingyi_icis_engine.utils.*;

public class MedicationOrderGroupServiceTests extends TestsBase {
    public MedicationOrderGroupServiceTests(
        @Autowired MedicationOrderGroupService orderGroupService,
        @Autowired PatientRecordRepository patientRecordRepo,
        @Autowired MedicalOrderRepository medOrdRepo,
        @Autowired MedicationOrderGroupRepository medOrdGroupRepo,
        @Autowired MedicationFrequencyRepository freqRepo,
        @Autowired ConfigProtoService configProtoService,
        @Autowired SettingsStore settingsStore,
        @Autowired MedicationOrderRules orderRules,
        @Autowired MedicationCatalogRepository catalogRepo,
        @Autowired LockExecutor lockExecutor
    ) {
        this.deptId = "10003";

        this.orderGroupService = orderGroupService;
        this.patientRecordRepo = patientRecordRepo;
        this.medOrdRepo = medOrdRepo;
        this.medOrdGroupRepo = medOrdGroupRepo;
        this.freqRepo = freqRepo;
        this.configProtoService = configProtoService;
        this.settingsStore = settingsStore;
        this.orderRules = orderRules;
        this.catalogRepo = catalogRepo;
        this.lockExecutor = lockExecutor;
        this.patientTestUtils = new PatientTestUtils();
        this.medTestUtils = new MedicationTestUtils(configProtoService.getConfig().getMedication(), freqRepo);

        initMedOrderGroupSettings();
    }

    @Test
    public void testGenerateSimpliestOrderGroup() {
        // Patient: hisPatientId101, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            101L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        // SystemSetting
        assertThat(orderRules.isOrderTypeValid(medOgSettings, "西药", "")).isTrue();
        assertThat(orderRules.isOrderTypeValid(medOgSettings, "中药", "")).isTrue();
        assertThat(orderRules.isOrderTypeValid(medOgSettings, "其他", "")).isFalse();
        assertThat(orderRules.isOrderStatusValid(medOgSettings, "未审核")).isFalse();
        assertThat(orderRules.isOrderStatusValid(medOgSettings, "已审核")).isTrue();
        assertThat(orderRules.isOrderRouteValid(medOgSettings, "不允许的口服")).isFalse();
        assertThat(orderRules.isOrderRouteValid(medOgSettings, "静推")).isTrue();

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_1", patient.getHisPatientId(), "group_id_1", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId101");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_1");
        assertThat(orderGroups.get(0).getDeptId()).isEqualTo(deptId);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t "})
    public void testOneTimeOrderWithMissingFrequency(String frequency) {
        withLockedHisFixture(1102L, patient -> {
            MedicalOrder order = newOrderWithFrequency(patient, "missing_frequency", 1, frequency);
            medOrdRepo.save(order);
            medOrdRepo.save(newOrderWithFrequency(patient, "explicit_once", 1, ONCE_CODE_DEFAULT));
            MedicalOrder invalidDuration = newOrderWithFrequency(patient, "invalid_duration", 99,
                frequency);
            medOrdRepo.save(invalidDuration);

            List<MedicationOrderGroup> groups =
                orderGroupService.syncFromHis(patient, medOgSettings);

            assertThat(groups).hasSize(1);
            assertThat(groups.get(0).getOrderDurationType()).isEqualTo(1);
            assertThat(groups.get(0).getFreqCode()).isEqualTo(ONCE_CODE_DEFAULT);
            assertThat(groups.get(0).getInconsistencyExplanation()).isEmpty();
            MedicationDosageGroupPB dosage =
                ProtoUtils.decodeDosageGroup(groups.getFirst().getMedicationDosageGroup());
            assertThat(dosage.getMdCount()).isEqualTo(3);
            // The fallback belongs to the generated group, not the HIS source record.
            assertThat(medOrdRepo.findByOrderId(order.getOrderId()).orElseThrow().getFreqCode())
                .isEqualTo(frequency);
            MedicalOrder storedInvalidDuration =
                medOrdRepo.findByOrderId(invalidDuration.getOrderId()).orElseThrow();
            assertThat(storedInvalidDuration.getOrderDurationType()).isEqualTo(99);
            assertThat(storedInvalidDuration.getFreqCode()).isEqualTo(frequency);

            MedOrderGroupSettingsPB changedSettings =
                medOgSettings.toBuilder().setOnceCode("his-once-new").build();
            MedicationOrderGroup updated =
                orderGroupService.syncFromHis(patient, changedSettings).getFirst();
            assertThat(updated.getId()).isEqualTo(groups.getFirst().getId());
            assertThat(updated.getFreqCode()).isEqualTo(ONCE_CODE_DEFAULT);
            assertThat(updated.getInconsistencyExplanation()).isEmpty();
        });
    }

    @Test
    public void usesConfiguredOnceCodeForMissingHisFrequency() {
        withLockedHisFixture(1102L, patient -> {
            String onceCode = "his-once-configured";
            MedOrderGroupSettingsPB settings = medOgSettings.toBuilder()
                .setOnceCode("  " + onceCode + " ").build();
            settingsStore.saveMedOrderGroupSettingsPB(deptId, settings, "tester");
            MedicalOrder missing = medOrdRepo.save(newOrderWithFrequency(
                patient, "missing_custom_frequency", DURATION_ONE_TIME, null));
            medOrdRepo.save(newOrderWithFrequency(
                patient, "explicit_custom_frequency", DURATION_ONE_TIME, onceCode));

            MedicationOrderGroup group = orderGroupService.syncFromHis(
                patient, settingsStore.getMedOrderGroupSettingsPB(deptId)).getFirst();

            assertThat(group.getFreqCode()).isEqualTo(onceCode);
            assertThat(group.getInconsistencyExplanation()).isEmpty();
            assertThat(freqRepo.existsByCode(onceCode)).isFalse();
            assertThat(medOrdRepo.findByOrderId(missing.getOrderId()).orElseThrow().getFreqCode())
                .isNull();
        });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t "})
    public void testLongTermOrderStillRequiresFrequency(String frequency) {
        withLockedHisFixture(1102L, patient -> {
            medOrdRepo.save(newOrderWithFrequency(patient, "missing_frequency", 0, frequency));

            assertThat(orderGroupService.syncFromHis(patient, medOgSettings)).isEmpty();
        });
    }

    @Test
    public void testOneTimeOrderKeepsExplicitFrequency() {
        withLockedHisFixture(1102L, patient -> {
            medOrdRepo.save(newOrderWithFrequency(
                patient, "explicit_frequency", 1, "explicit_frequency_code"));

            List<MedicationOrderGroup> groups =
                orderGroupService.syncFromHis(patient, medOgSettings);

            assertThat(groups).hasSize(1);
            assertThat(groups.get(0).getFreqCode()).isEqualTo("explicit_frequency_code");
        });
    }

    private MedicalOrder newOrderWithFrequency(
        PatientRecord patient, String orderId, int durationType, String frequency
    ) {
        LocalDateTime orderTime = TimeUtils.getLocalTime(2024, 9, 11);
        return medTestUtils.newMedicalOrder(
            orderId, patient.getHisPatientId(), "missing_frequency_group", "doctor_1",
            deptId, "西药", "已审核", orderTime,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            durationType, orderTime, frequency, 0, "route_code_1", "route_name_1",
            "reviewer_1", orderTime, orderTime);
    }

    @Test
    public void testFilterMedicalOrders() {
        // Patient: hisPatientId102, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            102L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id", patient.getHisPatientId(), "group_id_2", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));

        // 中药
        medOrd.setOrderId("order_id_2");
        medOrd.setOrderType("其他");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setOrderType("西药");

        // 未审核
        medOrd.setOrderId("order_id_3");
        medOrd.setStatus("未审核");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setStatus("已审核");

        // 不允许的口服
        medOrd.setOrderId("order_id_4");
        medOrd.setAdministrationRouteCode("不允许的口服");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setAdministrationRouteCode("code_1");

        assertThat(medOrdRepo.findByHisPatientIdAndAdmissionTime(
            "hisPatientId102", TimeUtils.getLocalTime(2024, 9, 10))).hasSize(3);
        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(0);
    }

    @Test
    public void testInconsistentFields() {
        // Patient: hisPatientId103, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            103L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id", patient.getHisPatientId(), "group_id_3", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));

        // 1st order
        medOrd.setOrderId("order_id_5");
        medOrd = medOrdRepo.save(medOrd);

        // inconsistent field: ordering_doctor
        medOrd.setOrderId("order_id_6");
        medOrd.setOrderingDoctor("doctor_2");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setOrderingDoctor("doctor_1");

        // inconsistent field: ordering_doctor_id
        medOrd.setOrderId("order_id_7");
        medOrd.setOrderingDoctorId("doctor_2-Id");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setOrderingDoctorId("doctor_1-Id");

        // inconsistent field: order_type
        medOrd.setOrderId("order_id_8");
        medOrd.setOrderType("中药");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setOrderType("西药");

        // inconsistent field: status
        medOrd.setOrderId("order_id_9");
        medOrd.setStatus("已开立");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setStatus("已审核");

        // inconsistent field: order_time
        medOrd.setOrderId("order_id_10");
        medOrd.setOrderTime(TimeUtils.getLocalTime(2024, 9, 12));
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setOrderTime(TimeUtils.getLocalTime(2024, 9, 11));

        // inconsistent field: order_duration_type
        medOrd.setOrderId("order_id_11");
        medOrd.setOrderDurationType(1);
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setOrderDurationType(0);

        // inconsistent field: plan_time
        medOrd.setOrderId("order_id_12");
        medOrd.setPlanTime(TimeUtils.getLocalTime(2024, 9, 12));
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setPlanTime(TimeUtils.getLocalTime(2024, 9, 11));

        // inconsistent field: freq_code
        medOrd.setOrderId("order_id_13");
        medOrd.setFreqCode("freq_code_2");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setFreqCode("freq_code_1");

        // inconsistent field: first_day_exe_count
        medOrd.setOrderId("order_id_14");
        medOrd.setFirstDayExeCount(1);
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setFirstDayExeCount(0);

        // inconsistent field: administration_route_code
        medOrd.setOrderId("order_id_15");
        medOrd.setAdministrationRouteCode("route_code_2");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setAdministrationRouteCode("route_code_1");

        // inconsistent field: administration_route_name
        medOrd.setOrderId("order_id_16");
        medOrd.setAdministrationRouteName("route_name_2");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setAdministrationRouteName("route_name_1");

        // inconsistent field: reviewer
        medOrd.setOrderId("order_id_17");
        medOrd.setReviewer("reviewer_2");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setReviewer("reviewer_1");

        // inconsistent field: reviewer_id
        medOrd.setOrderId("order_id_18");
        medOrd.setReviewerId("reviewer_2-Id");
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setReviewerId("reviewer_1-Id");

        // inconsistent field: review_time
        medOrd.setOrderId("order_id_19");
        medOrd.setReviewTime(TimeUtils.getLocalTime(2024, 9, 12));
        medOrd = medOrdRepo.save(medOrd);
        medOrd.setReviewTime(TimeUtils.getLocalTime(2024, 9, 11));

        assertThat(medOrdRepo.findByHisPatientIdAndAdmissionTime(
            "hisPatientId103", TimeUtils.getLocalTime(2024, 9, 10))).hasSize(15);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId103");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_3");
        Set<String> inconsistentFields = new HashSet<>(
            Arrays.asList(orderGroups.get(0).getInconsistencyExplanation().split(",")));
        assertThat(inconsistentFields).hasSize(14);
        assertThat(inconsistentFields).contains("ordering_doctor");
        assertThat(inconsistentFields).contains("ordering_doctor_id");
        assertThat(inconsistentFields).contains("order_type");
        assertThat(inconsistentFields).contains("status");
        assertThat(inconsistentFields).contains("order_time");
        assertThat(inconsistentFields).contains("order_duration_type");
        assertThat(inconsistentFields).contains("plan_time");
        assertThat(inconsistentFields).contains("freq_code");
        assertThat(inconsistentFields).contains("first_day_exe_count");
        assertThat(inconsistentFields).contains("administration_route_code");
        assertThat(inconsistentFields).contains("administration_route_name");
        assertThat(inconsistentFields).contains("reviewer");
        assertThat(inconsistentFields).contains("reviewer_id");
        assertThat(inconsistentFields).contains("review_time");
    }

    @Test
    public void testConsistentFields() {
        // Patient: hisPatientId104, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            104L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        // order_id_20
        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_20", patient.getHisPatientId(), "group_id_4", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        // order_id_21
        medOrd.setOrderId("order_id_21");
        medOrd.setOrderCode("med_code_4");
        medOrd.setOrderName("med_name_4");
        medOrd.setSpec("spec_2");
        medOrd.setDose(2.0);
        medOrd.setDoseUnit("g");
        medOrd.setMedicationType("med_type_2");
        medOrd = medOrdRepo.save(medOrd);

        assertThat(medOrdRepo.findByHisPatientIdAndAdmissionTime(
            "hisPatientId104", TimeUtils.getLocalTime(2024, 9, 10))).hasSize(2);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId104");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_4");
        assertThat(orderGroups.get(0).getInconsistencyExplanation()).isEmpty();
        // test running date should be after 2024-9-15
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(0);  // medication_order_validity_type_valid

        MedicalOrderIdsPB orderIds = ProtoUtils.decodeOrderIds(
            orderGroups.get(0).getMedicalOrderIds());
        assertThat(orderIds.getIdList()).hasSize(2);
        assertThat(orderIds.getIdList()).contains("order_id_20");
        assertThat(orderIds.getIdList()).contains("order_id_21");

        MedicationDosageGroupPB medDosageGroup = ProtoUtils.decodeDosageGroup(
            orderGroups.get(0).getMedicationDosageGroup());
        assertThat(medDosageGroup.getMdList()).hasSize(2);

        MedicationDosagePB dosage = medDosageGroup.getMdList().get(0);
        assertThat(dosage.getCode()).isEqualTo("med_code_3");
        assertThat(dosage.getName()).isEqualTo("med_name_3");
        assertThat(dosage.getSpec()).isEqualTo("spec_1");
        assertThat(dosage.getDose()).isEqualTo(1.0);
        assertThat(dosage.getDoseUnit()).isEqualTo("mg");
        assertThat(dosage.getType()).isEmpty();

        dosage = medDosageGroup.getMdList().get(1);
        assertThat(dosage.getCode()).isEqualTo("med_code_4");
        assertThat(dosage.getName()).isEqualTo("med_name_4");
        assertThat(dosage.getSpec()).isEqualTo("spec_2");
        assertThat(dosage.getDose()).isEqualTo(2.0);
        assertThat(dosage.getDoseUnit()).isEqualTo("g");
        assertThat(dosage.getType()).isEqualTo("med_type_2");

        assertThat(catalogRepo.findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
            "med_code_3", "med_name_3", "spec_1", null)).isPresent();
        assertThat(catalogRepo.findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
            "med_code_4", "med_name_4", "spec_2", null)).isPresent();
    }

    @Test
    public void testOrderGroupCanceled() {
        // Patient: hisPatientId105, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            105L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_22", patient.getHisPatientId(), "group_id_5", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd.setStopTime(TimeUtils.getLocalTime(2024, 9, 12));
        medOrd.setCancelTime(TimeUtils.getLocalTime(2024, 9, 13));
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        // test running date should be after 2024-9-15
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(2);  // medication_order_validity_type_canceled
    }

    @Test
    public void testOrderGroupCanceledByDepartmentStatusWithoutTimestamp() {
        // Patient: hisPatientId105, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            111L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        String canceledStatus = "科室取消";
        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_28", patient.getHisPatientId(), "group_id_10", "doctor_1",
            deptId, "西药", canceledStatus, TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd.setStopTime(TimeUtils.getLocalTime(2024, 9, 12));
        medOrd.setCancelTime(null);
        medOrd = medOrdRepo.save(medOrd);

        MedOrderGroupSettingsPB settings = medOgSettings.toBuilder()
            .setStatusCanceledTxt(canceledStatus).build();
        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, settings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getCancelTime()).isNull();
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(2);  // medication_order_validity_type_canceled
    }

    @Test
    public void testOrderGroupStopped() {
        // Patient: hisPatientId106, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            106L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_23", patient.getHisPatientId(), "group_id_6", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd.setStopTime(TimeUtils.getLocalTime(2024, 9, 12));
        medOrd.setCancelTime(null);
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        // test running date should be after 2024-9-15
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(1);  // medication_order_validity_type_stopped
    }

    @Test
    public void testOverwriteOrderGroup() {
        // Patient: hisPatientId107, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            107L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_24", patient.getHisPatientId(), "group_id_7", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId107");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_7");
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(0);  // medication_order_validity_type_valid
        final Long mogId1 = orderGroups.get(0).getId();

        MedicalOrderIdsPB orderIds = ProtoUtils.decodeOrderIds(
            orderGroups.get(0).getMedicalOrderIds());
        assertThat(orderIds.getIdList()).hasSize(1);
        assertThat(orderIds.getIdList()).contains("order_id_24");

        MedicationDosageGroupPB medDosageGroup = ProtoUtils.decodeDosageGroup(
            orderGroups.get(0).getMedicationDosageGroup());
        assertThat(medDosageGroup.getMdList()).hasSize(1);
        assertThat(medDosageGroup.getMdList().get(0).getCode()).isEqualTo("med_code_3");

        // medical order is updated
        medOrd.setOrderId("order_id_25");
        medOrd.setOrderCode("med_code_4");
        medOrd.setOrderName("med_name_4");
        medOrd.setSpec("spec_2");
        medOrd.setDose(2.0);
        medOrd.setDoseUnit("g");
        medOrd.setMedicationType("med_type_2");
        medOrd = medOrdRepo.save(medOrd);

        orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId107");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_7");
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(0);  // medication_order_validity_type_valid
        final Long mogId2 = orderGroups.get(0).getId();

        orderIds = ProtoUtils.decodeOrderIds(orderGroups.get(0).getMedicalOrderIds());
        assertThat(orderIds.getIdList()).hasSize(2);
        assertThat(orderIds.getIdList()).contains("order_id_24");
        assertThat(orderIds.getIdList()).contains("order_id_25");

        medDosageGroup = ProtoUtils.decodeDosageGroup(orderGroups.get(0).getMedicationDosageGroup());
        assertThat(medDosageGroup.getMdList()).hasSize(2);
        assertThat(medDosageGroup.getMdList().get(0).getCode()).isEqualTo("med_code_3");
        assertThat(medDosageGroup.getMdList().get(1).getCode()).isEqualTo("med_code_4");

        // mogId1 was overwritten.
        List<MedicationOrderGroup> mogList = medOrdGroupRepo.findByPatientIdAndGroupId(
            patient.getId(), "group_id_7");
        assertThat(mogList).hasSize(2);
        assertThat(mogList.get(0).getId()).isEqualTo(mogId2);
        assertThat(mogList.get(0).getOrderValidity()).isEqualTo(0);
        assertThat(mogList.get(0).isSuperseded()).isFalse();
        assertThat(mogList.get(1).getId()).isEqualTo(mogId1);
        assertThat(mogList.get(1).getOrderValidity()).isEqualTo(0);
        assertThat(mogList.get(1).isSuperseded()).isTrue();
    }

    @Test
    public void testUpdateOrderGroup() {
        // Patient: hisPatientId108, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            108L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_26", patient.getHisPatientId(), "group_id_8", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId108");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_8");
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(0);  // medication_order_validity_type_valid
        final Long mogId1 = orderGroups.get(0).getId();

        medOrd.setStopTime(TimeUtils.getLocalTime(2024, 9, 12));
        medOrd = medOrdRepo.save(medOrd);
        assertThat(medOrdRepo.findByHisPatientIdAndAdmissionTime(
            "hisPatientId108", TimeUtils.getLocalTime(2024, 9, 10))).hasSize(1);

        orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId108");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_8");
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(1);  // medication_order_validity_type_stopped
        assertThat(orderGroups.get(0).getId()).isEqualTo(mogId1);

        List<MedicationOrderGroup> mogList = medOrdGroupRepo.findByPatientIdAndGroupId(
            patient.getId(), "group_id_8");
        assertThat(mogList).hasSize(1);
        assertThat(mogList.get(0).getId()).isEqualTo(mogId1);
        assertThat(mogList.get(0).getOrderValidity()).isEqualTo(1);
    }

    @Test
    public void testGenerateDurationOnceOrderGroup() {
        // Patient: hisPatientId110, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            110L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_27", patient.getHisPatientId(), "group_id_9", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            1 /*临时医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId110");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_9");

        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(0);
        assertThat(orderGroups.get(0).getOrderDurationType()).isEqualTo(1);
        assertThat(orderGroups.get(0).isFromManual()).isFalse();
    }

    @Test
    public void testGenerateNonHisOrderGroup() {
        // Patient: hisPatientId109, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            109L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        PatientRecord savedPatient = patientRecordRepo.save(patient);

        // MedicationDosageGroupPB
        MedicationDosageGroupPB dosageGroup = MedicationDosageGroupPB.newBuilder()
            .addMd(MedicationDosagePB.newBuilder()
                .setCode("med_code_5")
                .setName("med_name_5")
                .setSpec("spec_5")
                .setDose(1.0)
                .setDoseUnit("mg")
                .build())
            .addMd(MedicationDosagePB.newBuilder()
                .setCode("med_code_6")
                .setName("med_name_6")
                .setSpec("spec_6")
                .setDose(1.0)
                .setDoseUnit("ml")
                .build())
            .build();
        final LocalDateTime orderTime = TimeUtils.getLocalTime(2024, 9, 11);
        MedicationOrderGroup mog = lockExecutor.execute(List.of(
            LockKeys.medicationOrderGroup(savedPatient.getId()), LockKeys.medications(),
            LockKeys.administrationMetadata()), () -> orderGroupService.createManualOrder(
                savedPatient, medOgSettings, "doctor_1", "doctor_1", orderTime, orderTime,
                dosageGroup, "route_code_1", "route_name_1", ""));
        assertThat(mog.getHisPatientId()).isEqualTo("hisPatientId109");
        assertThat(StrUtils.isBlank(mog.getGroupId())).isTrue();
        assertThat(StrUtils.isBlank(mog.getMedicalOrderIds())).isTrue();
        assertThat(mog.getHisMrn()).isEqualTo("mrn109");
        assertThat(mog.getOrderingDoctor()).isEqualTo("doctor_1");
        assertThat(mog.getOrderingDoctorId()).isEqualTo("doctor_1");
        assertThat(StrUtils.isBlank(mog.getOrderType())).isTrue();
        assertThat(StrUtils.isBlank(mog.getStatus())).isTrue();
        assertThat(mog.getOrderTime()).isEqualTo(orderTime);
        assertThat(mog.getStopTime()).isNull();
        assertThat(mog.getCancelTime()).isNull();
        assertThat(mog.getOrderValidity()).isEqualTo(0);
        assertThat(mog.isFromManual()).isTrue();
        assertThat(StrUtils.isBlank(mog.getInconsistencyExplanation())).isTrue();

        MedicationDosageGroupPB newDosageGroup = ProtoUtils.decodeDosageGroup(
            mog.getMedicationDosageGroup());
        assertThat(newDosageGroup.getMdList()).hasSize(2);
        assertThat(newDosageGroup.getMdList().get(0).getCode()).isEqualTo("med_code_5");
        assertThat(newDosageGroup.getMdList().get(1).getCode()).isEqualTo("med_code_6");

        assertThat(mog.getOrderDurationType()).isEqualTo(1);
        assertThat(mog.getPlanTime()).isEqualTo(orderTime);
        assertThat(StrUtils.isBlank(mog.getFreqCode())).isTrue();
        assertThat(mog.getFirstDayExeCount()).isNull();
        assertThat(mog.getAdministrationRouteCode()).isEqualTo("route_code_1");
        assertThat(mog.getAdministrationRouteName()).isEqualTo("route_name_1");
        assertThat(StrUtils.isBlank(mog.getReviewer())).isTrue();
        assertThat(StrUtils.isBlank(mog.getReviewerId())).isTrue();
        assertThat(mog.getReviewTime()).isNull();

        assertThat(catalogRepo.findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
            "med_code_5", "med_name_5", "spec_5", null)).isEmpty();
        assertThat(catalogRepo.findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
            "med_code_6", "med_name_6", "spec_6", null)).isEmpty();
    }

    @Test
    public void testOrderGroupDisplayName_Normal() {
        // Patient: hisPatientId108, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            112L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_29", patient.getHisPatientId(), "group_id_11", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_2", "med_name_2", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        medOrd = medTestUtils.newMedicalOrder(
            "order_id_30", patient.getHisPatientId(), "group_id_11", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_1", "med_name_1", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId112");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_11");
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(0);  // medication_order_validity_type_valid
        final MedicationDosageGroupPB medDosageGroup = ProtoUtils.decodeDosageGroup(
            orderGroups.get(0).getMedicationDosageGroup());
        assertThat(medDosageGroup.getDisplayName()).isEqualTo("med_name_2(1mg) + med_name_1(1mg)");
    }

    @Test
    public void testOrderGroupDisplayName_Deprioritized() {
        // Patient: hisPatientId108, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            113L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_31", patient.getHisPatientId(), "group_id_12", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_2", "med_name_2_氯化钠", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        medOrd = medTestUtils.newMedicalOrder(
            "order_id_32", patient.getHisPatientId(), "group_id_12", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_1", "med_name_1", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        medOrd = medTestUtils.newMedicalOrder(
            "order_id_33", patient.getHisPatientId(), "group_id_12", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "spec_1", 1.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId113");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_12");
        assertThat(orderGroups.get(0).getOrderValidity()).isEqualTo(0);  // medication_order_validity_type_valid
        final MedicationDosageGroupPB medDosageGroup = ProtoUtils.decodeDosageGroup(
            orderGroups.get(0).getMedicationDosageGroup());
        assertThat(medDosageGroup.getDisplayName()).isEqualTo("med_name_1(1mg) + med_name_3(1mg) + med_name_2_氯化钠(1mg)");
    }

    @Test
    public void updatesDisplayNameInPlaceButStillVersionsAnActualDoseChange() {
        withLockedHisFixture(1103L, patient -> {
            String groupId = "group_dose_display";
            String medicationName = "剂量显示测试药品";
            LocalDateTime orderTime = TimeUtils.getLocalTime(2024, 9, 11);
            MedicalOrder order = medOrdRepo.save(medTestUtils.newMedicalOrder(
                "order_dose_display", patient.getHisPatientId(), groupId, "doctor_1",
                deptId, "西药", "已审核", orderTime,
                "med_dose_display", medicationName, "spec_1", 1.21, "mg",
                DURATION_LONG_TERM, orderTime, "freq_code_1",
                0, "route_dose_display", "剂量显示测试途径", "reviewer_1",
                orderTime, orderTime));
            settingsStore.saveMedOrderGroupSettingsPB(
                deptId, medOgSettings.toBuilder().setDoseDecimalPlaces(2).build(), "admin");
            MedicationOrderGroup original = orderGroupService.syncFromHis(
                patient, settingsStore.getMedOrderGroupSettingsPB(deptId)).getFirst();
            Long originalId = original.getId();
            int valid = VALIDITY_NORMAL;
            assertThat(original.getOrderValidity()).isEqualTo(valid);
            MedicationDosageGroupPB originalDosage =
                ProtoUtils.decodeDosageGroup(original.getMedicationDosageGroup());
            assertThat(originalDosage.getDisplayName())
                .isEqualTo(medicationName + "(" + StrUtils.formatDouble(1.21, 2) + "mg)");

            settingsStore.saveMedOrderGroupSettingsPB(
                deptId, medOgSettings.toBuilder().setDoseDecimalPlaces(1).build(), "admin");
            MedicationOrderGroup renamed = orderGroupService.syncFromHis(
                patient, settingsStore.getMedOrderGroupSettingsPB(deptId)).getFirst();
            assertThat(renamed.getId()).isEqualTo(originalId);
            assertThat(renamed.getOrderValidity()).isEqualTo(valid);

            entityManager.flush();
            entityManager.clear();
            assertThat(medOrdGroupRepo.findByPatientIdAndGroupId(patient.getId(), groupId))
                .extracting(MedicationOrderGroup::getId).containsExactly(originalId);
            MedicationDosageGroupPB stored = ProtoUtils.decodeDosageGroup(
                medOrdGroupRepo.findById(originalId).orElseThrow().getMedicationDosageGroup());
            assertThat(stored.getDisplayName())
                .isEqualTo(medicationName + "(" + StrUtils.formatDouble(1.21, 1) + "mg)");
            assertThat(stored.getMd(0).getDose()).isEqualTo(1.21);

            order.setDose(1.24);
            medOrdRepo.saveAndFlush(order);
            MedicationOrderGroup updated = orderGroupService.syncFromHis(
                patient, settingsStore.getMedOrderGroupSettingsPB(deptId)).getFirst();
            assertThat(updated.getId()).isNotEqualTo(originalId);
            assertThat(updated.getOrderValidity()).isEqualTo(valid);
            assertThat(updated.getMedicalOrderIds()).isEqualTo(original.getMedicalOrderIds());
            MedicationDosageGroupPB updatedDosage =
                ProtoUtils.decodeDosageGroup(updated.getMedicationDosageGroup());
            assertThat(updatedDosage.getDisplayName()).isEqualTo(stored.getDisplayName());
            assertThat(updatedDosage.getMd(0).getDose()).isEqualTo(1.24);
            assertThat(medOrdGroupRepo.findByPatientIdAndGroupId(patient.getId(), groupId))
                .extracting(MedicationOrderGroup::getId)
                .containsExactly(updated.getId(), originalId);
            MedicationOrderGroup previous = medOrdGroupRepo.findById(originalId).orElseThrow();
            assertThat(previous.getOrderValidity()).isEqualTo(valid);
            assertThat(previous.isSuperseded()).isTrue();
        });
    }

    @Test
    void hisDisplayNameChangeMarksOnlyClinicalSnapshotsUsingTheGroupDosage() {
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            1104L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setId(null);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);
        MedicalOrder order = newOrderWithFrequency(
            patient, "snapshot_his_display_order", DURATION_LONG_TERM, "freq_code_1");
        order.setGroupId("snapshot_his_display_group");
        order.setDose(1.21);
        medOrdRepo.save(order);
        MedicationOrderGroup original = syncFromHisWithLocks(patient,
            medOgSettings.toBuilder().setDoseDecimalPlaces(2).build()).getFirst();

        LocalDate first = LocalDate.of(2024, 9, 11);
        LocalDate second = first.plusDays(1);
        for (LocalDate date : List.of(first, second)) {
            LocalDateTime time = TimeUtils.getUtcFromLocalDateTime(
                date.atTime(14, 0), configProtoService.getZoneId());
            MedicationExecutionRecord record = medTestUtils.newMedicationExecutionRecord(
                original.getId(), original.getGroupId(), patient.getId(), time, time, time,
                false, null, null, null, true, "route_code_1", "route_name_1", false,
                "admin", time);
            // 第二条已指定执行剂量，打印时不再读取医嘱组的展示名称。
            if (date.equals(second)) {
                record.setMedicationDosageGroup(original.getMedicationDosageGroup());
            }
            long id = executionRecords.save(record).getId();
            actions.save(MedicationExecutionAction.builder().medicationExecutionRecordId(id)
                .actionType(ACTION_TYPE_COMPLETE).createdAt(time).createAccountId("admin")
                .isDeleted(false).build());
        }

        List<PatientSnapshotPB> cached =
            snapshots.get(patient.getId(), List.of(first, second), false).getSecond();
        assertThat(cached).hasSize(2).allSatisfy(day ->
            assertThat(day.getMedicationReport().getExecution(0).getOrderDosageGroupPb())
                .isEqualTo(original.getMedicationDosageGroup()));
        MedicationOrderGroup renamed = syncFromHisWithLocks(patient,
            medOgSettings.toBuilder().setDoseDecimalPlaces(1).build()).getFirst();
        assertThat(renamed.getId()).isEqualTo(original.getId());
        assertThat(renamed.getMedicationDosageGroup())
            .isNotEqualTo(original.getMedicationDosageGroup());
        assertThat(jdbc.queryForList("""
            SELECT statistics_date FROM patient_snapshots
            WHERE pid = ? AND last_modified_at IS NOT NULL
            """, LocalDate.class, patient.getId())).containsExactly(first);
        List<PatientSnapshotPB> stored = jdbc.queryForList("""
            SELECT payload FROM patient_snapshots WHERE pid = ? ORDER BY statistics_date
            """, String.class, patient.getId()).stream()
            .map(ProtoUtils::decodePatientSnapshot).toList();
        assertThat(stored).hasSize(2).allSatisfy(day ->
            assertThat(day.hasMedicationReport()).isFalse());
        assertThat(stored.getLast())
            .isEqualTo(cached.getLast().toBuilder().clearMedicationReport().build());
    }

    private void initMedOrderGroupSettings() {
        this.medOgSettings = medTestUtils.newMedOrderGroupSettings(
            new ArrayList<>(List.of("西药", "中药")) /*allowedOrderTypes*/,
            new ArrayList<>(List.of("未审核")) /*denyStatuses*/,
            new ArrayList<>(List.of("不允许的口服")) /*denyRouteCodes*/,
            false /*omitFirstDayOrderExecution*/,
            false /*checkOrderTimeForLongTermExe*/,
            false /*forceGenExeOrdDay1*/,
            false /*checkOrderTimeForOneTimeExe*/,
            ONE_TIME_EXECUTION_STOP_STRATEGY_IGNORE /*oneTimeExeStopStrategy*/,
            8 /* notStartedExeRecAdvanceHours */,
            "已取消" /* status_canceled_txt */,
            new ArrayList<>(List.of("氯化钠")) /*deprioritizedMedNames*/
        );
        this.medOgSettings = medOgSettings.toBuilder()
            .addSpecialOrderType(
                SpecialOrderTypePB.newBuilder()
                    .setName("输血")
                    .addKeyword("白蛋白")
                    .addKeyword("血浆")
                    .build()
            )
            .build();
        settingsStore.saveMedOrderGroupSettingsPB(deptId, medOgSettings, "admin");
    }

    @Test
    public void testCalculateIntakeVolume() {
        // Patient: hisPatientId114, inIcu, 2024-9-10(admissionTime)
        PatientRecord patient = patientTestUtils.newPatientRecord(
            114L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        patient = patientRecordRepo.save(patient);

        assertThat(orderRules.isOrderTypeValid(medOgSettings, "西药", "")).isTrue();
        assertThat(orderRules.isOrderTypeValid(medOgSettings, "中药", "")).isTrue();
        assertThat(orderRules.isOrderTypeValid(medOgSettings, "其他", "")).isFalse();
        assertThat(orderRules.isOrderStatusValid(medOgSettings, "未审核")).isFalse();
        assertThat(orderRules.isOrderStatusValid(medOgSettings, "已审核")).isTrue();
        assertThat(orderRules.isOrderRouteValid(medOgSettings, "不允许的口服")).isFalse();
        assertThat(orderRules.isOrderRouteValid(medOgSettings, "静推")).isTrue();

        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_34", patient.getHisPatientId(), "group_id_13", "doctor_1",
            deptId, "西药", "已审核", TimeUtils.getLocalTime(2024, 9, 11) /*order_time*/,
            "med_code_3", "med_name_3", "1000ml:1g(10%)/20支", 2.0, "mg",
            0 /*长期医嘱*/, TimeUtils.getLocalTime(2024, 9, 11) /*plan_time*/, "freq_code_1",
            0 /* 首日分解次数 */, "route_code_1", "route_name_1",
            "reviewer_1", TimeUtils.getLocalTime(2024, 9, 11), TimeUtils.getLocalTime(2024, 9, 11));
        medOrd = medOrdRepo.save(medOrd);

        List<MedicationOrderGroup> orderGroups = syncFromHisWithLocks(patient, medOgSettings);
        assertThat(orderGroups).hasSize(1);
        assertThat(orderGroups.get(0).getHisPatientId()).isEqualTo("hisPatientId114");
        assertThat(orderGroups.get(0).getGroupId()).isEqualTo("group_id_13");
        assertThat(orderGroups.get(0).getDeptId()).isEqualTo(deptId);
        MedicationDosageGroupPB dosageGroupPB =
            ProtoUtils.decodeDosageGroup(orderGroups.get(0).getMedicationDosageGroup());
        assertThat(dosageGroupPB.getMdList()).hasSize(1);
        assertThat(dosageGroupPB.getMd(0).getIntakeVolMl()).isEqualTo(2.0);
    }

    @Test
    void hisRefreshKeepsThePreviousRateAfterTheCatalogEntryIsDeleted() {
        withLockedHisFixture(2991L, patient -> {
            MedicalOrder order = newOrderWithFrequency(patient, "retired_catalog_order", 0,
                "catalog_test_unknown_frequency");
            order.setOrderCode("retired_catalog_medication");
            order.setShouldCalculateRate(false);
            medOrdRepo.save(order);

            orderGroupService.syncFromHis(patient, medOgSettings);
            MedicationCatalog entry = catalogRepo.findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
                order.getOrderCode(), order.getOrderName(), order.getSpec(), null).orElseThrow();
            entry.setShouldCalculateRate(true);
            catalogRepo.save(entry);
            MedicationOrderGroup configured =
                orderGroupService.syncFromHis(patient, medOgSettings).getFirst();
            assertThat(ProtoUtils.decodeDosageGroup(configured.getMedicationDosageGroup())
                .getMd(0).getShouldCalculateRate()).isTrue();

            entry.setDeleted(true);
            catalogRepo.save(entry);
            MedicationOrderGroup refreshed =
                orderGroupService.syncFromHis(patient, medOgSettings).getFirst();
            assertThat(refreshed.getId()).isEqualTo(configured.getId());
            assertThat(refreshed.getMedicationDosageGroup())
                .isEqualTo(configured.getMedicationDosageGroup());
            assertThat(catalogRepo.findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
                order.getOrderCode(), order.getOrderName(), order.getSpec(), null)).isEmpty();
            assertThat(medOrdRepo.findByOrderId(order.getOrderId()).orElseThrow()
                .getShouldCalculateRate()).isFalse();
        });
    }

    @Test
    public void testSpecialOrderType() {
        assertThat(orderRules.isOrderTypeValid(medOgSettings, "输血", "白蛋白")).isTrue();
        assertThat(orderRules.isOrderTypeValid(medOgSettings, "输血", "血浆")).isTrue();
        assertThat(orderRules.isOrderTypeValid(medOgSettings, "输血", "其他")).isFalse();
    }

    private List<MedicationOrderGroup> syncFromHisWithLocks(
        PatientRecord patient, MedOrderGroupSettingsPB settings
    ) {
        return lockExecutor.execute(hisSyncLocks(patient.getId()),
            () -> orderGroupService.syncFromHis(patient, settings));
    }

    private void withLockedHisFixture(long seed, Consumer<PatientRecord> testBody) {
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            seed, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setId(null);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 9, 10));
        PatientRecord savedPatient = patientRecordRepo.save(patient);
        try {
            lockExecutor.execute(hisSyncLocks(savedPatient.getId()), () -> {
                testBody.accept(savedPatient);
                throw new RollbackFixture();
            });
        } catch (RollbackFixture ignored) {
            // 复用相同患者和医嘱夹具的用例依赖回滚隔离。
        } finally {
            patientRecordRepo.deleteById(savedPatient.getId());
        }
    }

    private static List<String> hisSyncLocks(long patientId) {
        return List.of(LockKeys.medicationOrderGroup(patientId), LockKeys.medications(),
            LockKeys.patientSnapshot(patientId), LockKeys.administrationMetadata(),
            LockKeys.medicationFrequencies());
    }

    private static final class RollbackFixture extends RuntimeException {}

    final private String deptId;

    private MedOrderGroupSettingsPB medOgSettings;

    private MedicationOrderGroupService orderGroupService;
    private PatientRecordRepository patientRecordRepo;
    private MedicalOrderRepository medOrdRepo;
    private MedicationOrderGroupRepository medOrdGroupRepo;
    private final MedicationFrequencyRepository freqRepo;
    private ConfigProtoService configProtoService;
    private final SettingsStore settingsStore;
    private MedicationOrderRules orderRules;
    private final MedicationCatalogRepository catalogRepo;
    private final LockExecutor lockExecutor;
    private PatientTestUtils patientTestUtils;
    private MedicationTestUtils medTestUtils;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MedicationExecutionActionRepository actions;
    @Autowired private MedicationExecutionRecordRepository executionRecords;
    @Autowired private SnapshotService snapshots;
}
