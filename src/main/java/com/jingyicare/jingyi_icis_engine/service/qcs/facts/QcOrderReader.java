package com.jingyicare.jingyi_icis_engine.service.qcs.facts;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository;
import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;

/** HIS 患者号只在实际在科时段内参与关联。只使用执行当时引用的用药组。 */
@Component
@RequiredArgsConstructor
public class QcOrderReader {
    @Transactional(readOnly = true)
    public void load(Map<Long, QcPatientFacts> facts, LocalDateTime until, boolean nursing) {
        if (facts.isEmpty()) return;
        Map<String, String> canceled = new HashMap<>();
        for (HisOrder order : repository.orders(List.copyOf(facts.keySet()), until)) {
            QcPatientFacts patient = facts.get(order.getPid());
            if (order.getOrderId() == null || order.getOrderId().isBlank()) continue;
            if (patient.stays().stream().noneMatch(stay -> stay.contains(order.getOrderTime()))) {
                continue;
            }
            String cancel = canceled.computeIfAbsent(patient.patient().getDeptId(),
                dept -> settings.getMedOrderGroupSettingsPB(dept).getStatusCanceledTxt());
            if (!cancel.isBlank() && cancel.equals(order.getStatus())) continue;
            patient.orders().put(order.getOrderId(), order);
        }
        List<Long> ids = facts.entrySet().stream().filter(e -> !e.getValue().orders().isEmpty())
            .map(Map.Entry::getKey).toList();
        if (ids.isEmpty()) return;
        for (Execution row : repository.executions(ids, until,
            MedicationOrderEnums.VALIDITY_CANCELED)) {
            facts.get(row.getPid()).executions().add(row);
        }
        if (!nursing) return;
        for (NursingSource row : repository.nursingSources(ids)) {
            facts.get(row.getPid()).nursingOrderIds().put(row.getId(), row.getMedicalOrderId());
        }
    }

    private final QcOrderRepository repository;
    private final SettingsStore settings;
}
