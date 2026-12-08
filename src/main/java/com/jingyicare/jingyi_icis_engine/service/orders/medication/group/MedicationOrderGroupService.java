package com.jingyicare.jingyi_icis_engine.service.orders.medication.group;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicalOrder;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicalOrderIdsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicalOrderRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderRules;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.execution.*;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.*;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationDoseCalculator;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationOrderGroupService {
    public MedicationOrderGroupService(
        MedicationOrderRules rules,
        MedicationCommand medications,
        MedicationFrequencyCommand frequencies,
        AdministrationCommand administration,
        MedicalOrderRepository medOrdRepo,
        MedicationOrderGroupRepository medOrdGroupRepo,
        MedicationSnapshotChanges snapshotChanges
    ) {
        this.rules = rules;
        this.medications = medications;
        this.frequencies = frequencies;
        this.administration = administration;
        this.medOrdRepo = medOrdRepo;
        this.medOrdGroupRepo = medOrdGroupRepo;
        this.snapshotChanges = snapshotChanges;
    }

    // 由调用方持患者用药锁，创建时加入调用方事务。
    @Transactional(propagation = Propagation.MANDATORY)
    public MedicationOrderGroup createManualOrder(
        PatientRecord patient, MedOrderGroupSettingsPB medOgSettings,
        String accountId/*ordering doctor*/, String accountName,
        LocalDateTime planTime, LocalDateTime orderTime,
        MedicationDosageGroupPB dosageGroup, String routeCode, String routeName, String note
    ) {
        MedicationOrderGroup group = new MedicationOrderGroup();
        group.setHisPatientId(patient.getHisPatientId());
        group.setPatientId(patient.getId());
        group.setGroupId("");
        group.setMedicalOrderIds("");
        group.setHisMrn(patient.getHisMrn());
        group.setOrderingDoctor(accountName);
        group.setOrderingDoctorId(accountId);
        group.setDeptId(patient.getDeptId());

        // 分组状态
        group.setOrderType("");
        group.setStatus("");
        group.setOrderTime(orderTime);
        group.setOrderValidity(VALIDITY_NORMAL);
        group.setFromManual(true);

        // 药物成分
        dosageGroup = dosageGroup.toBuilder()
            .setDisplayName(rules.getDosageGroupDisplayName(medOgSettings, dosageGroup))
            .build();
        group.setMedicationDosageGroup(
            Base64.getEncoder().encodeToString(dosageGroup.toByteArray()));
        if (!StrUtils.isBlank(routeCode) && !StrUtils.isBlank(routeName)) {
            administration.ensureRouteExists(patient.getDeptId(), routeCode, routeName);
        }

        // 药物执行参数
        group.setOrderDurationType(DURATION_ONE_TIME);
        group.setPlanTime(planTime);
        group.setFreqCode("");
        group.setAdministrationRouteCode(routeCode);
        group.setAdministrationRouteName(routeName);

        // 创建时间
        group.setNote(note);
        group.setCreatedAt(TimeUtils.getNowUtc());

        return medOrdGroupRepo.save(group);
    }

    public List<MedicationOrderGroup> listManualOrders(Long patientId) {
        return medOrdGroupRepo.findByPatientIdAndFromManualTrueOrderByIdDesc(patientId);
    }

    // 由调用方持患者用药锁同步 HIS。内容变更时保留旧组并创建新版本。
    @Transactional(propagation = Propagation.MANDATORY)
    public List<MedicationOrderGroup> syncFromHis(
        PatientRecord patient, MedOrderGroupSettingsPB medOgSettings
    ) {
        List<MedicationOrderGroup> resultGroups = new ArrayList<>();
        List<Long> changedDosageGroupIds = new ArrayList<>();
        Map<String, List<MedicalOrder>> groupsById =
            getMedicalOrdersByGroupId(patient.getHisPatientId(), patient.getAdmissionTime());
        for (Map.Entry<String, List<MedicalOrder>> entry : groupsById.entrySet()) {
            String groupId = entry.getKey();
            MedicationOrderGroup current = medOrdGroupRepo
                .findCurrentByPatientIdAndGroupId(patient.getId(), groupId).orElse(null);
            MedicationOrderGroup group = mergeOrders(
                patient, medOgSettings, groupId, entry.getValue(), current);
            if (group == null) continue;

            resultGroups.add(updateOrderGroups(group, current, changedDosageGroupIds));
        }

        snapshotChanges.markGroupDosageChanged(
            patient.getId(), changedDosageGroupIds, TimeUtils.getNowUtc());
        resultGroups.sort(Comparator.comparing(MedicationOrderGroup::getGroupId));
        return resultGroups;
    }

    public MedicationOrderGroup getOrderGroup(Long medOrderGroupId) {
        Optional<MedicationOrderGroup> optGroup = medOrdGroupRepo.findById(medOrderGroupId);
        return optGroup.orElse(null);
    }

    private Map<String /*group_id*/, List<MedicalOrder>> getMedicalOrdersByGroupId(
        String hisPatientId, LocalDateTime admissionTime
    ) {
        Map<String /*group_id*/, List<MedicalOrder>> orderGroups = new HashMap<>();
        List<MedicalOrder> medicalOrders =
            medOrdRepo.findByHisPatientIdAndAdmissionTime(hisPatientId, admissionTime);
        for (MedicalOrder order : medicalOrders) {
            if (StrUtils.isBlank(order.getGroupId())) {
                log.error("Group id not found for order: {}", order);
                continue;
            }
            orderGroups.computeIfAbsent(order.getGroupId(), groupId -> new ArrayList<>())
                .add(order);
        }

        return orderGroups;
    }

    private boolean isOrderValid(
        MedOrderGroupSettingsPB medOgSettings, MedicalOrder order, String frequencyCode
    ) {
        if (!rules.isOrderTypeValid(medOgSettings, order.getOrderType(), order.getOrderName())) {
            log.warn("order type is not qualified, order_type {}, setting.order_types {}",
                order.getOrderType(), medOgSettings.getAllowOrderTypeList());
            return false;
        }

        if (!rules.isOrderStatusValid(medOgSettings, order.getStatus())) {
            log.warn("order status is not qualified.");
            return false;
        }

        if (!rules.isOrderRouteValid(medOgSettings, order.getAdministrationRouteCode())) {
            log.warn("administration route code is not qualified.");
            return false;
        }

        if (StrUtils.isBlank(order.getOrderId()) ||
            StrUtils.isBlank(order.getHisPatientId()) ||
            StrUtils.isBlank(order.getGroupId()) ||
            StrUtils.isBlank(order.getOrderingDoctor()) ||
            StrUtils.isBlank(order.getOrderingDoctorId())
        ) {
            log.warn("some entity id is missed");
            return false;
        }

        if (order.getOrderTime() == null ||
            StrUtils.isBlank(order.getOrderCode()) ||
            StrUtils.isBlank(order.getOrderName()) ||
            order.getSpec() == null || order.getDose() == null || order.getDoseUnit() == null
        ) {
            log.warn("some dosage info is missed.");
            return false;
        }

        if (order.getPlanTime() == null || StrUtils.isBlank(frequencyCode)) {
            log.warn("some order exe arg is missed.");
            return false;
        }

        if (StrUtils.isBlank(order.getAdministrationRouteCode()) ||
            StrUtils.isBlank(order.getAdministrationRouteName())
        ) {
            log.warn("administration route code or name is missed.");
            return false;
        }

        return true;
    }

    private String getFrequencyCode(MedicalOrder order, String onceCode) {
        // HIS 临时医嘱可能不提供频次，合并时按一次执行处理，保留源医嘱字段。
        if (normalizeDurationType(order.getOrderDurationType()) == DURATION_ONE_TIME &&
            StrUtils.isBlank(order.getFreqCode())
        ) {
            return onceCode;
        }
        return order.getFreqCode();
    }

    private static <T> void checkAndSet(
        String fieldName, Set<T> fieldvals, Set<String> inconsistentFields, Consumer<T> setter
    ) {
        if (fieldvals == null || fieldvals.isEmpty()) {
            log.error("Error: {} values are null or empty", fieldName);
            return;
        }
        if (fieldvals.size() > 1) inconsistentFields.add(fieldName);
        setter.accept(fieldvals.iterator().next());
    }

    private MedicationOrderGroup mergeOrders(
        PatientRecord patient, MedOrderGroupSettingsPB medOgSettings,
        String groupId, List<MedicalOrder> orders, MedicationOrderGroup current
    ) {
        if (StrUtils.isBlank(groupId) || patient == null || orders == null || orders.isEmpty()) {
            log.error("invalid parameters to merge orders");
            return null;
        }

        MedicationDosageGroupPB previousDosage = current == null ? null
            : ProtoUtils.decodeDosageGroup(current.getMedicationDosageGroup());
        // 收集字段
        int qualifiedOrderCnt = 0;
        MedicalOrderIdsPB.Builder orderIdsBuilder = MedicalOrderIdsPB.newBuilder();
        MedicationDosageGroupPB.Builder dosageGroupBuilder = MedicationDosageGroupPB.newBuilder();
        Set<String> doctorSet = new HashSet<>();
        Set<String> doctorIdSet = new HashSet<>();
        Set<String> orderTypeSet = new HashSet<>();
        Set<String> statusSet = new HashSet<>();
        Set<LocalDateTime> orderTimeSet = new HashSet<>();
        Set<LocalDateTime> stopTimeSet = new HashSet<>();
        Set<LocalDateTime> cancelTimeSet = new HashSet<>();
        Set<Integer> orderDurationTypeSet = new HashSet<>();
        Set<LocalDateTime> planTimeSet = new HashSet<>();
        Set<String> freqCodeSet = new HashSet<>();
        Set<Integer> firstDayExeCountSet = new HashSet<>();
        Set<String> administrationRouteCodeSet = new HashSet<>();
        Set<String> administrationRouteNameSet = new HashSet<>();
        Set<String> reviewerSet = new HashSet<>();
        Set<String> reviewerIdSet = new HashSet<>();
        Set<LocalDateTime> reviewTimeSet = new HashSet<>();

        String onceCode = MedicationFrequencyReader.resolveOnceCode(medOgSettings);
        for (MedicalOrder order : orders) {
            String frequencyCode = getFrequencyCode(order, onceCode);
            if (!isOrderValid(medOgSettings, order, frequencyCode)) {
                log.warn("medical order is filtered {}", order);
                continue;
            }
            ++qualifiedOrderCnt;

            boolean shouldCalculateRate = medications.ensureHisMedication(order).orElseGet(() ->
                previousDosage != null && previousDosage.getMdList().stream()
                    .filter(dosage -> dosage.getCode().equals(order.getOrderCode())
                        && dosage.getName().equals(order.getOrderName())
                        && dosage.getSpec().equals(order.getSpec()))
                    .findFirst().map(MedicationDosagePB::getShouldCalculateRate).orElse(false));
            administration.ensureRouteExists(patient.getDeptId(),
                order.getAdministrationRouteCode(), order.getAdministrationRouteName());
            if (!MedicationFrequencyReader.isOnceCode(frequencyCode, onceCode)) {
                frequencies.ensureHisFrequency(frequencyCode);
            }
            orderIdsBuilder.addId(order.getOrderId());

            doctorSet.add(order.getOrderingDoctor());
            doctorIdSet.add(order.getOrderingDoctorId());
            orderTypeSet.add(order.getOrderType());
            statusSet.add(order.getStatus());
            orderTimeSet.add(order.getOrderTime().withSecond(0).withNano(0));
            if (order.getStopTime() != null) stopTimeSet.add(order.getStopTime());
            if (order.getCancelTime() != null) cancelTimeSet.add(order.getCancelTime());

            MedicationDosagePB.Builder dosageBuilder = MedicationDosagePB.newBuilder()
                .setCode(order.getOrderCode())
                .setName(order.getOrderName())
                .setSpec(order.getSpec())
                .setDose(order.getDose())
                .setDoseUnit(order.getDoseUnit())
                .setIntakeVolMl(MedicationDoseCalculator.calculateLiquidVolume(
                    order.getSpec(), order.getDose(), order.getDoseUnit()))
                .setRecommendSpeed(order.getRecommendSpeed())
                .setShouldCalculateRate(shouldCalculateRate);
            if (!StrUtils.isBlank(order.getMedicationNote())) {
                dosageBuilder.setNote(order.getMedicationNote());
            }
            if (!StrUtils.isBlank(order.getMedicationType())) {
                dosageBuilder.setType(order.getMedicationType());
            }
            if (!StrUtils.isBlank(order.getPaymentType())) {
                dosageBuilder.setPaymentType(order.getPaymentType());
            }
            dosageGroupBuilder.addMd(dosageBuilder.build());

            orderDurationTypeSet.add(normalizeDurationType(order.getOrderDurationType()));
            planTimeSet.add(order.getPlanTime().withSecond(0).withNano(0));
            freqCodeSet.add(frequencyCode);
            firstDayExeCountSet.add(order.getFirstDayExeCount());
            administrationRouteCodeSet.add(order.getAdministrationRouteCode());
            administrationRouteNameSet.add(order.getAdministrationRouteName());
            reviewerSet.add(order.getReviewer());
            reviewerIdSet.add(order.getReviewerId());
            reviewTimeSet.add(order.getReviewTime());
        }
        if (qualifiedOrderCnt == 0) {
            log.warn("medical order group {}, his_patient_id {}, is filtered.",
                groupId, patient.getHisPatientId());
            return null;
        }

        MedicationOrderGroup group = new MedicationOrderGroup();
        group.setHisPatientId(patient.getHisPatientId());
        group.setPatientId(patient.getId());
        group.setGroupId(groupId);
        group.setMedicalOrderIds(
            Base64.getEncoder().encodeToString(orderIdsBuilder.build().toByteArray()));
        group.setHisMrn(patient.getHisMrn());
        group.setDeptId(patient.getDeptId());

        Set<String> inconsistentFields = new LinkedHashSet<>();
        LocalDateTime now = TimeUtils.getNowUtc();
        checkAndSet("ordering_doctor", doctorSet, inconsistentFields, group::setOrderingDoctor);
        checkAndSet("ordering_doctor_id", doctorIdSet, inconsistentFields,
            group::setOrderingDoctorId);
        checkAndSet("order_type", orderTypeSet, inconsistentFields, group::setOrderType);
        checkAndSet("status", statusSet, inconsistentFields, group::setStatus);
        checkAndSet("order_time", orderTimeSet, inconsistentFields, group::setOrderTime);

        String statusCanceledTxt = medOgSettings.getStatusCanceledTxt();
        group.setOrderValidity(VALIDITY_NORMAL);
        boolean canceled = false;
        if (cancelTimeSet.size() > 0 ||
            (!StrUtils.isBlank(statusCanceledTxt) && statusSet.contains(statusCanceledTxt))
        ) {
            if (cancelTimeSet.size() > 0) {
                final LocalDateTime cancelTime = cancelTimeSet.iterator().next();
                group.setCancelTime(cancelTime);
            }
            canceled = true;
            group.setOrderValidity(VALIDITY_CANCELED);
        }

        if (stopTimeSet.size() > 0) {
            final LocalDateTime stopTime = stopTimeSet.iterator().next();
            group.setStopTime(stopTime);
            if (!canceled && now.isAfter(stopTime)) {
                group.setOrderValidity(VALIDITY_STOPPED);
            }
        }

        MedicationDosageGroupPB dosageGroup = dosageGroupBuilder.build();
        dosageGroup = dosageGroup.toBuilder().setDisplayName(
            rules.getDosageGroupDisplayName(medOgSettings, dosageGroup)).build();
        group.setMedicationDosageGroup(
            Base64.getEncoder().encodeToString(dosageGroup.toByteArray()));

        checkAndSet("order_duration_type", orderDurationTypeSet, inconsistentFields,
            group::setOrderDurationType);

        checkAndSet("plan_time", planTimeSet, inconsistentFields, group::setPlanTime);
        if (freqCodeSet.size() == 2 && freqCodeSet.contains(ONCE_CODE_DEFAULT)
            && freqCodeSet.contains(onceCode)) {
            // 同组包含两种单次编码时，优先沿用已有医嘱组的编码。
            group.setFreqCode(current != null && freqCodeSet.contains(current.getFreqCode())
                ? current.getFreqCode() : onceCode);
        } else {
            checkAndSet("freq_code", freqCodeSet, inconsistentFields, group::setFreqCode);
        }
        checkAndSet("first_day_exe_count", firstDayExeCountSet, inconsistentFields,
            group::setFirstDayExeCount);
        checkAndSet("administration_route_code", administrationRouteCodeSet, inconsistentFields,
            group::setAdministrationRouteCode);
        checkAndSet("administration_route_name", administrationRouteNameSet, inconsistentFields,
            group::setAdministrationRouteName);
        checkAndSet("reviewer", reviewerSet, inconsistentFields, group::setReviewer);
        checkAndSet("reviewer_id", reviewerIdSet, inconsistentFields, group::setReviewerId);
        checkAndSet("review_time", reviewTimeSet, inconsistentFields, group::setReviewTime);
        if (!inconsistentFields.isEmpty()) {
            group.setInconsistencyExplanation(String.join(",", inconsistentFields));
        }
        group.setCreatedAt(now);

        return group;
    }

    private MedicationOrderGroup updateOrderGroups(
        MedicationOrderGroup orderGroup, MedicationOrderGroup curMog,
        /* OUT */ List<Long> changedDosageGroupIds
    ) {
        if (curMog == null) {
            medOrdGroupRepo.save(orderGroup);
            return orderGroup;
        }

        String currentDosageGroup = curMog.getMedicationDosageGroup();
        String nextDosageGroup = orderGroup.getMedicationDosageGroup();
        boolean dosageGroupChanged = !Objects.equals(currentDosageGroup, nextDosageGroup);
        int currentDurationType = normalizeDurationType(curMog.getOrderDurationType());
        if (!Objects.equals(curMog.getHisPatientId(), orderGroup.getHisPatientId()) ||
            !Objects.equals(curMog.getMedicalOrderIds(), orderGroup.getMedicalOrderIds()) ||
            !Objects.equals(curMog.getOrderingDoctor(), orderGroup.getOrderingDoctor()) ||
            !Objects.equals(curMog.getOrderType(), orderGroup.getOrderType()) ||
            !Objects.equals(curMog.getStatus(), orderGroup.getStatus()) ||
            !Objects.equals(curMog.getOrderTime(), orderGroup.getOrderTime()) ||
            !Objects.equals(curMog.getInconsistencyExplanation(),
                orderGroup.getInconsistencyExplanation()) ||
            (dosageGroupChanged &&
                !sameDosageGroupIgnoringDisplayName(currentDosageGroup, nextDosageGroup)) ||
            currentDurationType != orderGroup.getOrderDurationType() ||
            !Objects.equals(curMog.getPlanTime(), orderGroup.getPlanTime()) ||
            !Objects.equals(curMog.getFreqCode(), orderGroup.getFreqCode()) ||
            !Objects.equals(curMog.getFirstDayExeCount(), orderGroup.getFirstDayExeCount()) ||
            !Objects.equals(curMog.getAdministrationRouteCode(),
                orderGroup.getAdministrationRouteCode()) ||
            !Objects.equals(curMog.getAdministrationRouteName(),
                orderGroup.getAdministrationRouteName()) ||
            !Objects.equals(curMog.getReviewer(), orderGroup.getReviewer()) ||
            !Objects.equals(curMog.getReviewerId(), orderGroup.getReviewerId()) ||
            !Objects.equals(curMog.getReviewTime(), orderGroup.getReviewTime())
        ) {
            curMog.setSuperseded(true);
            medOrdGroupRepo.save(curMog);
            medOrdGroupRepo.save(orderGroup);
            return orderGroup;
        }
        boolean update = false;
        if (dosageGroupChanged) {
            curMog.setMedicationDosageGroup(nextDosageGroup);
            changedDosageGroupIds.add(curMog.getId());
            update = true;
        }
        if (!Objects.equals(curMog.getStopTime(), orderGroup.getStopTime())) {
            update = true;
            curMog.setStopTime(orderGroup.getStopTime());
        }
        if (!Objects.equals(curMog.getCancelTime(), orderGroup.getCancelTime())) {
            update = true;
            curMog.setCancelTime(orderGroup.getCancelTime());
        }
        if (normalizeValidity(curMog.getOrderValidity()) != orderGroup.getOrderValidity()) {
            update = true;
            curMog.setOrderValidity(orderGroup.getOrderValidity());
        }
        if (update) curMog = medOrdGroupRepo.save(curMog);

        return curMog;
    }

    private static boolean sameDosageGroupIgnoringDisplayName(String current, String next) {
        MedicationDosageGroupPB currentGroup = ProtoUtils.decodeDosageGroup(current);
        MedicationDosageGroupPB nextGroup = ProtoUtils.decodeDosageGroup(next);
        return currentGroup != null && nextGroup != null
            && currentGroup.toBuilder().clearDisplayName().build()
                .equals(nextGroup.toBuilder().clearDisplayName().build());
    }

    private final MedicationOrderRules rules;
    private final MedicationCommand medications;
    private final MedicationFrequencyCommand frequencies;
    private final AdministrationCommand administration;
    private final MedicalOrderRepository medOrdRepo;
    private final MedicationOrderGroupRepository medOrdGroupRepo;
    private final MedicationSnapshotChanges snapshotChanges;
}
