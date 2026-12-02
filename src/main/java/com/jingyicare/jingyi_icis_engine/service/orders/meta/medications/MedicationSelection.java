package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

@Component
public class MedicationSelection {
    public MedicationSelection(MedicationReader reader) {
        this.reader = reader;
    }

    // 调用方持有药品目录锁，直到补录或执行记录保存完成。
    public Pair<StatusCode, MedicationDosageGroupPB> prepare(
        MedicationDosageGroupPB requested, MedicationDosageGroupPB previous
    ) {
        Map<Identity, Deque<MedicationDosagePB>> retained = new HashMap<>();
        if (previous != null) {
            for (MedicationDosagePB item : previous.getMdList()) {
                retained.computeIfAbsent(identity(item), key -> new ArrayDeque<>()).add(item);
            }
        }

        MedicationDosageGroupPB.Builder result = requested.toBuilder().clearMd();
        for (MedicationDosagePB item : requested.getMdList()) {
            Identity key = identity(item);
            Deque<MedicationDosagePB> matches = retained.get(key);
            if (matches != null && !matches.isEmpty()) {
                MedicationDosagePB existing = matches.removeFirst();
                MedicationDosagePB.Builder edited = item.toBuilder().clearCompany()
                    .setShouldCalculateRate(existing.getShouldCalculateRate());
                if (existing.hasCompany()) edited.setCompany(existing.getCompany());
                result.addMd(edited);
                continue;
            }
            if (!item.hasCatalogId()) {
                // 旧快照没有目录 ID，只有确定命中已停用条目时才拦截。
                if (reader.existsDeleted(key.code(), key.name(), key.spec(), key.company())) {
                    return new Pair<>(StatusCode.MEDICATION_CATALOG_DELETED, null);
                }
                result.addMd(item);
                continue;
            }

            MedicationCatalog entry = reader.findById(key.id()).orElse(null);
            if (entry == null) return new Pair<>(StatusCode.MEDICATION_NOT_FOUND, null);
            if (entry.isDeleted()) return new Pair<>(StatusCode.MEDICATION_CATALOG_DELETED, null);
            if (!entry.getCode().equals(key.code()) || !entry.getName().equals(key.name())
                || !entry.getSpec().equals(key.spec())
                || (item.hasCompany() && !Objects.equals(entry.getCompany(), key.company()))) {
                return new Pair<>(StatusCode.MEDICATION_NOT_FOUND, null);
            }

            MedicationDosagePB.Builder selected = item.toBuilder().clearCompany()
                .setShouldCalculateRate(entry.isShouldCalculateRate());
            if (entry.getCompany() != null) selected.setCompany(entry.getCompany());
            result.addMd(selected);
        }
        return new Pair<>(StatusCode.OK, result.build());
    }

    private static Identity identity(MedicationDosagePB item) {
        return new Identity(item.hasCatalogId() ? item.getCatalogId() : null,
            item.getCode(), item.getName(), item.getSpec(),
            MedicationMapper.normalizeCompany(item.getCompany()));
    }

    private record Identity(Long id, String code, String name, String spec, String company) {}

    private final MedicationReader reader;
}
