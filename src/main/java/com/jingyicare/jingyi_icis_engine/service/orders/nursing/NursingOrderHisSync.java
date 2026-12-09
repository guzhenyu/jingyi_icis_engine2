package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
class NursingOrderHisSync {
    NursingOrderHisSync(
        ProtoConfig protoConfig, MedicalOrderRepository medicalOrderRepo,
        NursingOrderRepository orderRepo, MedicationFrequencyReader frequencyReader,
        SettingsStore settingsStore, NursingOrderCompletionChanges completionChanges
    ) {
        this.medicalOrderRepo = medicalOrderRepo;
        this.orderRepo = orderRepo;
        this.frequencyReader = frequencyReader;
        this.settingsStore = settingsStore;
        this.completionChanges = completionChanges;
        this.canceledStatus = protoConfig.getConfig().getMedication()
            .getOrderGroupSettings().getStatusCanceledTxt();
    }

    /** 调用方已取得患者护嘱锁及患者快照锁。 */
    @Transactional(propagation = Propagation.MANDATORY)
    StatusCode sync(PatientRecord patient, String actor) {
        if (!Objects.equals(patient.getAdmissionStatus(), PatientEnums.ADMISSION_STATUS_ADMITTED)) {
            return StatusCode.OK;
        }
        if (StrUtils.isBlank(patient.getHisPatientId()) || patient.getAdmissionTime() == null) {
            log.warn("HIS 患者编号或入科时间为空，跳过同步护嘱，pid={}", patient.getId());
            return StatusCode.OK;
        }

        List<SyncCandidate> candidates = findCandidates(patient);
        if (candidates.isEmpty()) return StatusCode.OK;

        Set<String> orderIds = candidates.stream().map(candidate -> candidate.source().getOrderId())
            .collect(Collectors.toSet());
        Map<String, NursingOrder> existing = orderRepo.findByMedicalOrderIdIn(orderIds).stream()
            .collect(Collectors.toMap(NursingOrder::getMedicalOrderId, Function.identity()));
        List<SyncCandidate> ownedCandidates = candidates.stream().filter(candidate -> {
            MedicalOrder source = candidate.source();
            NursingOrder order = existing.get(source.getOrderId());
            return (candidate.fullSync() || NursingOrderEnums.isHisSynced(order))
                && sameOwner(patient, source, order);
        }).toList();

        Set<String> frequencyCodes = ownedCandidates.stream().filter(SyncCandidate::fullSync)
            .map(candidate -> candidate.source().getFreqCode()).collect(Collectors.toSet());
        Set<String> unsupportedCodes =
            frequencyReader.findHisUnsupportedNursingOrderCodes(frequencyCodes);
        for (SyncCandidate candidate : ownedCandidates) {
            MedicalOrder source = candidate.source();
            if (candidate.fullSync() && unsupportedCodes.contains(source.getFreqCode())) {
                log.error("频次不支持护嘱，orderId={}, freqCode={}",
                    source.getOrderId(), source.getFreqCode());
                return StatusCode.NURSING_ORDER_FREQUENCY_NOT_EXISTS;
            }
        }

        // 整批校验完成后，再修改持久化实体。
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        Map<String, NursingOrder> updates = new LinkedHashMap<>();
        Map<String, String> previousNames = new HashMap<>();
        for (SyncCandidate candidate : ownedCandidates) {
            MedicalOrder source = candidate.source();
            String orderId = source.getOrderId();
            NursingOrder order = updates.getOrDefault(orderId, existing.get(orderId));
            if (order != null && Boolean.TRUE.equals(order.getIsDeleted())) continue;

            if (candidate.fullSync()) {
                if (order == null) {
                    order = NursingOrder.builder()
                        .pid(patient.getId())
                        .deptId(patient.getDeptId())
                        .isDeleted(false)
                        .build();
                } else if (order.getId() != null && !previousNames.containsKey(orderId)) {
                    previousNames.put(orderId, order.getName());
                }
                applyHisOrder(source, nowUtc, order);
            } else if (!applyHisStop(source, nowUtc, order)) {
                continue;
            }

            order.setSyncedAt(nowUtc);
            order.setModifiedBy(actor);
            order.setModifiedAt(nowUtc);
            updates.put(orderId, order);
        }
        if (!updates.isEmpty()) orderRepo.saveAll(updates.values());
        List<NursingOrder> renamed = previousNames.entrySet().stream()
            .filter(entry -> !Objects.equals(
                entry.getValue(), updates.get(entry.getKey()).getName()))
            .map(entry -> updates.get(entry.getKey()))
            .toList();
        completionChanges.markOrdersChanged(renamed, nowUtc);
        return StatusCode.OK;
    }

    private List<SyncCandidate> findCandidates(PatientRecord patient) {
        Map<String, Set<String>> namesByType = new HashMap<>();
        for (MedicalOrderTypeNamePB rule : settingsStore.getNursingOrderSettingsPB(
            patient.getDeptId()).getAllowedOrderTypeList()) {
            namesByType.computeIfAbsent(rule.getType(), type -> new HashSet<>())
                .addAll(rule.getNameList());
        }

        List<SyncCandidate> valid = new ArrayList<>();
        for (MedicalOrder order : medicalOrderRepo.findByHisPatientIdAndAdmissionTime(
            patient.getHisPatientId(), patient.getAdmissionTime()
        )) {
            boolean allowed = order.getOrderName() != null
                && namesByType.getOrDefault(order.getOrderType(), Set.of())
                    .contains(order.getOrderName());
            boolean stopping = order.getStopTime() != null || order.getCancelTime() != null
                || isCanceledStatus(order);
            if (!allowed && !stopping) continue;
            if (!Objects.equals(order.getDeptId(), patient.getDeptId())) {
                if (allowed) {
                    log.warn("HIS 科室与患者科室不一致，跳过同步护嘱，orderId={}, pid={}",
                        order.getOrderId(), patient.getId());
                }
                continue;
            }
            if (StrUtils.isBlank(order.getOrderId())) {
                if (allowed) log.warn("HIS 护嘱编号为空，跳过同步，pid={}", patient.getId());
                continue;
            }

            boolean fullSync = allowed && validFullOrder(order);
            if (fullSync || stopping) valid.add(new SyncCandidate(order, fullSync));
        }
        return valid;
    }

    private static boolean validFullOrder(MedicalOrder order) {
        if (StrUtils.isBlank(order.getOrderName()) || StrUtils.isBlank(order.getFreqCode())
            || order.getOrderTime() == null) {
            log.warn("HIS 护嘱必填字段为空，跳过完整同步，orderId={}", order.getOrderId());
            return false;
        }
        if (toNursingDuration(order.getOrderDurationType()) == null) {
            log.warn("无法识别 HIS 护嘱时长，跳过完整同步，orderId={}, durationType={}",
                order.getOrderId(), order.getOrderDurationType());
            return false;
        }
        return true;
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
        MedicalOrder source, LocalDateTime nowUtc, /* OUT */ NursingOrder order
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

        LocalDateTime stopTime = resolveStopTime(source, order.getStopTime(), nowUtc);
        order.setStopTime(stopTime);
        order.setStopBy(stopTime == null ? null : doctor);
    }

    private boolean applyHisStop(
        MedicalOrder source, LocalDateTime nowUtc, /* OUT */ NursingOrder order
    ) {
        LocalDateTime stopTime = resolveStopTime(source, order.getStopTime(), nowUtc);
        String doctor = StrUtils.isBlank(source.getOrderingDoctor())
            ? "" : source.getOrderingDoctor();
        if (Objects.equals(order.getStopTime(), stopTime)
            && Objects.equals(order.getStopBy(), doctor)) {
            return false;
        }
        order.setStopTime(stopTime);
        order.setStopBy(doctor);
        return true;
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

    private LocalDateTime resolveStopTime(
        MedicalOrder source, LocalDateTime previousStopTime, LocalDateTime nowUtc
    ) {
        if (source.getCancelTime() != null) return trimToMinute(source.getCancelTime());

        LocalDateTime stopTime = source.getStopTime();
        if (isCanceledStatus(source)) {
            // 只有取消状态时保留较早的截止，避免反复同步把停止时间往后推。
            if (stopTime == null || nowUtc.isBefore(stopTime)) stopTime = nowUtc;
            if (previousStopTime != null && previousStopTime.isBefore(stopTime)) {
                stopTime = previousStopTime;
            }
        }
        return trimToMinute(stopTime);
    }

    private boolean isCanceledStatus(MedicalOrder order) {
        return !StrUtils.isBlank(canceledStatus)
            && Objects.equals(canceledStatus, order.getStatus());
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

    private record SyncCandidate(MedicalOrder source, boolean fullSync) {}

    private final MedicalOrderRepository medicalOrderRepo;
    private final NursingOrderRepository orderRepo;
    private final MedicationFrequencyReader frequencyReader;
    private final SettingsStore settingsStore;
    private final NursingOrderCompletionChanges completionChanges;
    private final String canceledStatus;
}
