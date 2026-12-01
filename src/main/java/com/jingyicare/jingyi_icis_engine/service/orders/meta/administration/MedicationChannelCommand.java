package com.jingyicare.jingyi_icis_engine.service.orders.meta.administration;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationChannel;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MEnums;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationChannelRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
@Slf4j
public class MedicationChannelCommand {
    public MedicationChannelCommand(
        Config config,
        MedicationChannelRepository repository,
        LockExecutor lockExecutor
    ) {
        this.repository = repository;
        this.lockExecutor = lockExecutor;

        MEnums enums = config.getMedication().getEnums();
        this.defaults = List.of(
            enums.getMedicationChannelPendingConfirmation().toBuilder().setId(0).build(),
            enums.getMedicationChannelIntravenous().toBuilder().setId(1).build(),
            enums.getMedicationChannelNasointestinal().toBuilder().setId(2).build()
        );
        this.reservedIds = defaults.stream()
            .map(EnumValue::getId).collect(Collectors.toUnmodifiableSet());
    }

    public StatusCode add(int id, String name, String actor) {
        if (!isValid(id, name)) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            if (repository.existsById(id)) return StatusCode.MEDICATION_CHANNEL_ALREADY_EXISTS;
            repository.save(MedicationChannelMapper.toMedicationChannelEntity(id, name));
            log.info("新增用药通道 {}，操作人 {}", id, actor);
            return StatusCode.OK;
        });
    }

    public StatusCode update(int id, String name, String actor) {
        if (!isValid(id, name)) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            MedicationChannel existing = repository.findById(id).orElse(null);
            if (existing == null) return StatusCode.MEDICATION_CHANNEL_NOT_FOUND;
            existing.setName(name);
            repository.save(existing);
            log.info("修改用药通道 {}，操作人 {}", id, actor);
            return StatusCode.OK;
        });
    }

    public StatusCode delete(int id, String actor) {
        if (id < 0) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            MedicationChannel existing = repository.findById(id).orElse(null);
            if (existing == null) return StatusCode.MEDICATION_CHANNEL_NOT_FOUND;
            if (reservedIds.contains(id)) {
                return StatusCode.MEDICATION_CHANNEL_RESERVED;
            }
            repository.delete(existing);
            log.info("删除用药通道 {}，操作人 {}", id, actor);
            return StatusCode.OK;
        });
    }

    public void initialize() {
        lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            Set<Integer> existingIds = repository.findAll().stream()
                .map(MedicationChannel::getId).collect(Collectors.toSet());
            if (existingIds.isEmpty()) {
                repository.saveAll(defaults.stream()
                    .map(value -> MedicationChannelMapper.toMedicationChannelEntity(
                        value.getId(), value.getName()))
                    .toList());
                return null;
            }

            List<Integer> missingIds = defaults.stream().map(EnumValue::getId)
                .filter(id -> !existingIds.contains(id)).toList();
            if (!missingIds.isEmpty()) {
                throw new IllegalStateException("缺少内置用药通道 ID " + missingIds);
            }
            return null;
        });
    }

    private static boolean isValid(int id, String name) {
        return id >= 0 && !StrUtils.isBlank(name) && name.codePointCount(0, name.length()) <= 10;
    }

    private final MedicationChannelRepository repository;
    private final LockExecutor lockExecutor;
    private final List<EnumValue> defaults;
    private final Set<Integer> reservedIds;
}
