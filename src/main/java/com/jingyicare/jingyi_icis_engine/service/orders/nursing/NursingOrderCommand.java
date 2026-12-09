package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrdersReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StopNursingOrderReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderIssueInputPB;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderRepository;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing.NursingOrderTemplateReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@RequiredArgsConstructor
class NursingOrderCommand {
    Pair<StatusCode, List<Long>> issue(AddNursingOrdersReq req, String actor) {
        if (req.getPid() <= 0) return issueFailure(StatusCode.PATIENT_NOT_IN_ICU);
        return locks.forPatientWithFrequencies(req.getPid(), () -> {
            PatientRecord patient = patientReader.getPatientRecordInIcu(req.getPid());
            if (patient == null) return issueFailure(StatusCode.PATIENT_NOT_IN_ICU);
            if (req.getOrderList().isEmpty()) return new Pair<>(StatusCode.OK, List.of());

            Set<Integer> templateIds = req.getOrderList().stream()
                .map(NursingOrderIssueInputPB::getOrderTemplateId).collect(Collectors.toSet());
            Set<Integer> existingTemplateIds = templateReader.findExistingTemplateIds(templateIds);
            Set<String> freqCodes = req.getOrderList().stream()
                .map(NursingOrderIssueInputPB::getMedicationFreqCode).collect(Collectors.toSet());
            Set<String> supportedCodes = frequencyReader.findActiveNursingOrderCodes(freqCodes);
            List<LocalDateTime> orderTimes = req.getOrderList().stream()
                .map(order -> TimeUtils.fromIso8601String(order.getOrderTimeIso8601(), "UTC"))
                .toList();
            Set<LocalDateTime> validTimes = orderTimes.stream().filter(Objects::nonNull)
                .map(TimeUtils::roundToMicros).collect(Collectors.toSet());
            Set<IssueKey> usedKeys = new HashSet<>();
            if (!validTimes.isEmpty()) {
                for (NursingOrder order : orderRepo.findByPidAndOrderTemplateIdInAndOrderTimeIn(
                    req.getPid(), templateIds, validTimes
                )) {
                    usedKeys.add(new IssueKey(order.getOrderTemplateId(), order.getOrderTime()));
                }
            }

            for (int i = 0; i < req.getOrderCount(); i++) {
                NursingOrderIssueInputPB input = req.getOrder(i);
                if (!existingTemplateIds.contains(input.getOrderTemplateId())) {
                    return issueFailure(StatusCode.NURSING_ORDER_DEPT_TEMPLATE_NOT_EXISTS);
                }
                if (!supportedCodes.contains(input.getMedicationFreqCode())) {
                    return issueFailure(StatusCode.NURSING_ORDER_FREQUENCY_NOT_EXISTS);
                }
                LocalDateTime orderTime = orderTimes.get(i);
                if (orderTime == null) return issueFailure(StatusCode.INVALID_NURSING_ORDER_TIME);
                if (orderTime.isBefore(patient.getAdmissionTime())) {
                    return issueFailure(StatusCode.NURSING_ORDER_TIME_BEFORE_ADMISSION);
                }
                if (!usedKeys.add(new IssueKey(input.getOrderTemplateId(), orderTime))) {
                    return issueFailure(StatusCode.NURSING_ORDER_ALREADY_EXISTS);
                }
            }

            LocalDateTime nowUtc = TimeUtils.getNowUtc();
            List<NursingOrder> orders = new ArrayList<>(req.getOrderCount());
            for (int i = 0; i < req.getOrderCount(); i++) {
                NursingOrderIssueInputPB input = req.getOrder(i);
                LocalDateTime stopTime =
                    TimeUtils.fromIso8601String(input.getStopTimeIso8601(), "UTC");
                LocalDateTime orderTime = orderTimes.get(i);
                if (stopTime != null && !stopTime.isAfter(orderTime)) {
                    return issueFailure(StatusCode.NURSING_ORDER_STOP_TIME_IS_NOT_AFTER_ORDER_TIME);
                }
                orders.add(NursingOrderMapper.toNursingOrderEntity(
                    input, patient, actor, nowUtc, orderTime, stopTime));
            }
            List<Long> ids = orderRepo.saveAll(orders).stream().map(NursingOrder::getId).toList();
            return new Pair<>(StatusCode.OK, ids);
        });
    }

    StatusCode stop(StopNursingOrderReq req, String actor) {
        LocalDateTime stopTime = TimeUtils.fromIso8601String(req.getStopTimeIso8601(), "UTC");
        if (req.getIdList().isEmpty()) {
            return stopTime == null ? StatusCode.INVALID_NURSING_ORDER_STOP_TIME : StatusCode.OK;
        }
        return locks.forOrders(req.getIdList(), () -> {
            Map<Long, NursingOrder> byId = readOrdersById(req.getIdList());
            for (Long id : req.getIdList()) {
                NursingOrder order = byId.get(id);
                if (order == null) return StatusCode.NURSING_ORDER_NOT_EXISTS;
                if (NursingOrderEnums.isHisSynced(order)) {
                    return StatusCode.NURSING_ORDER_HIS_SYNCED_NOT_EDITABLE;
                }
            }
            if (stopTime == null) return StatusCode.INVALID_NURSING_ORDER_STOP_TIME;
            LocalDateTime nowUtc = TimeUtils.getNowUtc();
            byId.values().forEach(order -> {
                order.setStopBy(actor);
                order.setStopTime(stopTime);
                if (!StrUtils.isBlank(req.getNote())) order.setNote(req.getNote());
                order.setModifiedBy(actor);
                order.setModifiedAt(nowUtc);
            });
            orderRepo.saveAll(byId.values());
            return StatusCode.OK;
        }, StatusCode.NURSING_ORDER_NOT_EXISTS);
    }

    StatusCode delete(DeleteNursingOrderReq req, String actor) {
        if (req.getIdList().isEmpty()) return StatusCode.OK;
        return locks.forOrderDeletion(req.getIdList(), () -> {
            Map<Long, NursingOrder> byId = readOrdersById(req.getIdList());
            if (byId.values().stream().anyMatch(NursingOrderEnums::isHisSynced)) {
                return StatusCode.NURSING_ORDER_HIS_SYNCED_NOT_EDITABLE;
            }
            LocalDateTime nowUtc = TimeUtils.getNowUtc();
            List<NursingOrder> activeOrders = byId.values().stream()
                .filter(order -> !Boolean.TRUE.equals(order.getIsDeleted())).toList();
            byId.values().forEach(order -> {
                order.setIsDeleted(true);
                order.setDeletedBy(actor);
                order.setDeletedAt(nowUtc);
            });
            orderRepo.saveAll(byId.values());
            completionChanges.markOrdersChanged(activeOrders, nowUtc);
            return StatusCode.OK;
        }, StatusCode.OK);
    }

    private Map<Long, NursingOrder> readOrdersById(List<Long> orderIds) {
        return orderRepo.findAllById(orderIds).stream()
            .collect(Collectors.toMap(NursingOrder::getId, Function.identity()));
    }

    private static Pair<StatusCode, List<Long>> issueFailure(StatusCode code) {
        return new Pair<>(code, List.of());
    }

    private record IssueKey(int templateId, LocalDateTime orderTime) {
        IssueKey {
            orderTime = TimeUtils.roundToMicros(orderTime);
        }
    }

    private final NursingOrderLocks locks;
    private final NursingOrderTemplateReader templateReader;
    private final MedicationFrequencyReader frequencyReader;
    private final PatientReader patientReader;
    private final NursingOrderRepository orderRepo;
    private final NursingOrderCompletionChanges completionChanges;
}
