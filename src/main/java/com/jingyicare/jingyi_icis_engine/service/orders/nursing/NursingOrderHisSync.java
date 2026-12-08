package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicalOrder;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.MedicalOrderTypeNamePB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicalOrderRepository;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
class NursingOrderHisSync {
    NursingOrderHisSync(
        ProtoConfig protoConfig, MedicalOrderRepository medicalOrderRepo,
        NursingOrderRepository orderRepo, MedicationFrequencyReader frequencyReader
    ) {
        this.medicalOrderRepo = medicalOrderRepo;
        this.orderRepo = orderRepo;
        this.frequencyReader = frequencyReader;
        this.allowedOrders = protoConfig.getConfig().getNursingOrder().getAllowedOrderTypeList();
        this.canceledStatus = protoConfig.getConfig().getMedication()
            .getOrderGroupSettings().getStatusCanceledTxt();
    }

    /** 调用方已取得患者护嘱锁。 */
    @Transactional(propagation = Propagation.MANDATORY)
    StatusCode sync(PatientRecord patient, String actor) {
        if (!Objects.equals(patient.getAdmissionStatus(), PatientEnums.ADMISSION_STATUS_ADMITTED)) {
            return StatusCode.OK;
        }
        if (StrUtils.isBlank(patient.getHisPatientId()) || patient.getAdmissionTime() == null) {
            log.warn("HIS 患者编号或入科时间为空，跳过同步护嘱，pid={}", patient.getId());
            return StatusCode.OK;
        }

        List<MedicalOrder> candidates = validOrders(patient);
        if (candidates.isEmpty()) return StatusCode.OK;

        Set<String> orderIds = candidates.stream().map(MedicalOrder::getOrderId)
            .collect(Collectors.toSet());
        Map<String, NursingOrder> existing = orderRepo.findByMedicalOrderIdIn(orderIds).stream()
            .collect(Collectors.toMap(NursingOrder::getMedicalOrderId, Function.identity()));
        List<MedicalOrder> ownedCandidates = candidates.stream()
            .filter(order -> sameOwner(patient, order, existing.get(order.getOrderId())))
            .toList();
        Set<String> frequencyCodes = ownedCandidates.stream().map(MedicalOrder::getFreqCode)
            .collect(Collectors.toSet());
        Set<String> unsupportedCodes =
            frequencyReader.findHisUnsupportedNursingOrderCodes(frequencyCodes);
        for (MedicalOrder order : ownedCandidates) {
            if (unsupportedCodes.contains(order.getFreqCode())) {
                log.error("频次不支持护嘱，orderId={}, freqCode={}",
                    order.getOrderId(), order.getFreqCode());
                return StatusCode.NURSING_ORDER_FREQUENCY_NOT_EXISTS;
            }
        }

        // 整批校验完成后，再修改持久化实体。
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        Map<String, NursingOrder> updates = new LinkedHashMap<>();
        for (MedicalOrder medicalOrder : ownedCandidates) {
            String orderId = medicalOrder.getOrderId();
            NursingOrder order = updates.getOrDefault(orderId, existing.get(orderId));
            if (order != null && Boolean.TRUE.equals(order.getIsDeleted())) continue;
            if (order == null) {
                order = NursingOrder.builder()
                    .pid(patient.getId())
                    .deptId(patient.getDeptId())
                    .isDeleted(false)
                    .build();
            }
            applyHisOrder(medicalOrder, actor, nowUtc, order);
            updates.put(orderId, order);
        }
        if (!updates.isEmpty()) orderRepo.saveAll(updates.values());
        return StatusCode.OK;
    }

    private List<MedicalOrder> validOrders(PatientRecord patient) {
        List<MedicalOrder> valid = new ArrayList<>();
        for (MedicalOrder order : medicalOrderRepo.findByHisPatientIdAndAdmissionTime(
            patient.getHisPatientId(), patient.getAdmissionTime()
        )) {
            if (!isAllowed(order)) continue;
            if (!Objects.equals(order.getDeptId(), patient.getDeptId())) {
                log.warn("HIS 科室与患者科室不一致，跳过同步护嘱，orderId={}, pid={}",
                    order.getOrderId(), patient.getId());
                continue;
            }
            if (StrUtils.isBlank(order.getOrderId()) || StrUtils.isBlank(order.getOrderName())
                || StrUtils.isBlank(order.getFreqCode()) || order.getOrderTime() == null) {
                log.warn("HIS 护嘱必填字段为空，跳过同步，orderId={}", order.getOrderId());
                continue;
            }
            if (toNursingDuration(order.getOrderDurationType()) == null) {
                log.warn("无法识别 HIS 护嘱时长，跳过同步，orderId={}, durationType={}",
                    order.getOrderId(), order.getOrderDurationType());
                continue;
            }
            valid.add(order);
        }
        return valid;
    }

    private boolean isAllowed(MedicalOrder order) {
        return order != null && allowedOrders.stream()
            .anyMatch(rule -> Objects.equals(rule.getType(), order.getOrderType())
                && rule.getNameList().contains(order.getOrderName()));
    }

    private static boolean sameOwner(
        PatientRecord patient, MedicalOrder sourceOrder, NursingOrder existing
    ) {
        if (existing == null || Objects.equals(existing.getPid(), patient.getId())) return true;
        log.warn("HIS 护嘱已属于其他患者，跳过同步，orderId={}, ownerPid={}, requestedPid={}",
            sourceOrder.getOrderId(), existing.getPid(), patient.getId());
        return false;
    }

    private void applyHisOrder(
        MedicalOrder source, String actor, LocalDateTime nowUtc, /* OUT */ NursingOrder order
    ) {
        String doctor = StrUtils.isBlank(source.getOrderingDoctor())
            ? "" : source.getOrderingDoctor();
        String medicationNote = source.getMedicationNote();

        order.setSource(NursingOrderEnums.SOURCE_MEDICAL_ORDERS);
        order.setMedicalOrderId(source.getOrderId());
        order.setMedicalOrderGroupId(source.getGroupId());
        order.setName(source.getOrderName()
            + (StrUtils.isBlank(medicationNote) ? "" : " - " + medicationNote));
        order.setDurationType(toNursingDuration(source.getOrderDurationType()));
        order.setMedicationFreqCode(source.getFreqCode());
        order.setOrderBy(doctor);
        order.setOrderTime(trimToMinute(source.getOrderTime()));
        order.setNote(buildNote(source));

        LocalDateTime stopTime = getStopTime(source, nowUtc);
        order.setStopTime(trimToMinute(stopTime));
        order.setStopBy(stopTime == null ? null : doctor);
        order.setSyncedAt(nowUtc);
        order.setModifiedBy(actor);
        order.setModifiedAt(nowUtc);
    }

    private static Integer toNursingDuration(Integer medicalDuration) {
        if (Objects.equals(medicalDuration, MedicationOrderEnums.DURATION_LONG_TERM)) {
            return NursingOrderEnums.DURATION_LONG_TERM;
        }
        if (Objects.equals(medicalDuration, MedicationOrderEnums.DURATION_ONE_TIME)) {
            return NursingOrderEnums.DURATION_ONE_TIME;
        }
        return null;
    }

    private LocalDateTime getStopTime(MedicalOrder order, LocalDateTime nowUtc) {
        if (order.getCancelTime() != null) return order.getCancelTime();
        if (!StrUtils.isBlank(canceledStatus)
            && Objects.equals(canceledStatus, order.getStatus())) {
            return nowUtc;
        }
        return order.getStopTime();
    }

    private static String buildNote(MedicalOrder order) {
        StringBuilder builder = new StringBuilder();
        if (!StrUtils.isBlank(order.getMedicationNote())) {
            builder.append(order.getMedicationNote()).append('\n');
        }
        builder.append("medical_orders.order_id=").append(order.getOrderId());
        if (!StrUtils.isBlank(order.getGroupId())) {
            builder.append(", medical_orders.group_id=").append(order.getGroupId());
        }
        return builder.toString();
    }

    private static LocalDateTime trimToMinute(LocalDateTime time) {
        return time == null ? null : time.withSecond(0).withNano(0);
    }

    private final MedicalOrderRepository medicalOrderRepo;
    private final NursingOrderRepository orderRepo;
    private final MedicationFrequencyReader frequencyReader;
    private final List<MedicalOrderTypeNamePB> allowedOrders;
    private final String canceledStatus;
}
