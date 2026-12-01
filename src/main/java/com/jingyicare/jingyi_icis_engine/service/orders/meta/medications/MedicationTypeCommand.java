package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationType;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MEnums;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationCatalogRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
@Slf4j
public class MedicationTypeCommand {
    public MedicationTypeCommand(
        Config config,
        MedicationTypeRepository repository,
        MedicationCatalogRepository catalogRepository,
        LockExecutor lockExecutor
    ) {
        this.repository = repository;
        this.catalogRepository = catalogRepository;
        this.lockExecutor = lockExecutor;

        MEnums enums = config.getMedication().getEnums();
        this.defaults = List.of(
            enums.getMedicationTypePendingConfirmation().toBuilder().setId(0).build(),
            enums.getMedicationTypeAntibiotics().toBuilder().setId(1).build(),
            enums.getMedicationTypeAntiInflammatory().toBuilder().setId(2).build(),
            enums.getMedicationTypeAnalgesics().toBuilder().setId(3).build()
        );
        this.reservedIds = defaults.stream()
            .map(EnumValue::getId).collect(Collectors.toUnmodifiableSet());
    }

    public StatusCode add(int id, String name, String actor) {
        if (!isValid(id, name)) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            if (repository.existsById(id)) return StatusCode.MEDICATION_TYPE_ALREADY_EXISTS;
            repository.save(MedicationTypeMapper.toMedicationTypeEntity(id, name));
            log.info("新增药品类型 {}，操作人 {}", id, actor);
            return StatusCode.OK;
        });
    }

    public StatusCode update(int id, String name, String actor) {
        if (!isValid(id, name)) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            MedicationType existing = repository.findById(id).orElse(null);
            if (existing == null) return StatusCode.MEDICATION_TYPE_NOT_FOUND;
            existing.setName(name);
            repository.save(existing);
            log.info("修改药品类型 {}，操作人 {}", id, actor);
            return StatusCode.OK;
        });
    }

    public StatusCode delete(int id, String actor) {
        if (id < 0) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            MedicationType existing = repository.findById(id).orElse(null);
            if (existing == null) return StatusCode.MEDICATION_TYPE_NOT_FOUND;
            if (reservedIds.contains(id) || catalogRepository.existsByType(id)) {
                return StatusCode.MEDICATION_TYPE_IN_USE;
            }
            repository.delete(existing);
            log.info("删除药品类型 {}，操作人 {}", id, actor);
            return StatusCode.OK;
        });
    }

    public void initialize() {
        lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            Set<Integer> existingIds = repository.findAll().stream()
                .map(MedicationType::getId).collect(Collectors.toSet());
            if (existingIds.isEmpty()) {
                repository.saveAll(defaults.stream()
                    .map(value -> MedicationTypeMapper.toMedicationTypeEntity(
                        value.getId(), value.getName()))
                    .toList());
                return null;
            }

            List<Integer> missingIds = defaults.stream().map(EnumValue::getId)
                .filter(id -> !existingIds.contains(id)).toList();
            if (!missingIds.isEmpty()) {
                throw new IllegalStateException("缺少内置药品类型 ID " + missingIds);
            }
            return null;
        });
    }

    private static boolean isValid(int id, String name) {
        return id >= 0 && !StrUtils.isBlank(name) && name.codePointCount(0, name.length()) <= 10;
    }

    private final MedicationTypeRepository repository;
    private final MedicationCatalogRepository catalogRepository;
    private final LockExecutor lockExecutor;
    private final List<EnumValue> defaults;
    private final Set<Integer> reservedIds;
}
