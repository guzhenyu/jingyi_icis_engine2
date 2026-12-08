package com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationFrequency;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationFrequencyRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing.NursingOrderTemplateReader;
import com.jingyicare.jingyi_icis_engine.service.orders.nursing.NursingOrderReader;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationFrequencyCommand {
    public MedicationFrequencyCommand(
        MedicationFrequencyRepository repository,
        MedicationOrderGroupRepository orderGroupRepository,
        NursingOrderReader nursingOrders,
        NursingOrderTemplateReader nursingTemplates,
        LockExecutor lockExecutor,
        @Value("${jingyi.orders.frequency.protect-in-use:false}") boolean protectInUse
    ) {
        this.repository = repository;
        this.orderGroupRepository = orderGroupRepository;
        this.nursingOrders = nursingOrders;
        this.nursingTemplates = nursingTemplates;
        this.lockExecutor = lockExecutor;
        this.protectInUse = protectInUse;
    }

    public Pair<StatusCode, Integer> addFrequency(
        MedicationFrequencySpec spec, String actor
    ) {
        return lockExecutor.execute(List.of(LockKeys.medicationFrequencies()), () -> {
            if (repository.findByCodeAndIsDeletedFalse(spec.getCode()).isPresent()) {
                return new Pair<>(StatusCode.FREQUENCY_ALREADY_EXISTS, 0);
            }
            if (MedicationFrequencyValidator.findViolation(spec).isPresent()) {
                return new Pair<>(StatusCode.INVALID_PARAM_VALUE, 0);
            }
            MedicationFrequency frequency =
                repository.save(MedicationFrequencyMapper.toMedicationFrequencyEntity(spec));
            log.info("New medication frequency added: code={}, name={}, by {}",
                frequency.getCode(), frequency.getName(), actor);
            return new Pair<>(StatusCode.OK, frequency.getId());
        });
    }

    // 调用方已持有频次锁，并排除配置中的一次性医嘱编码。
    @Transactional(propagation = Propagation.MANDATORY)
    public void ensureHisFrequency(String code) {
        if (StrUtils.isBlank(code) || repository.existsByCode(code)) return;

        MedicationFrequencySpec spec = MedicationFrequencySpec.newBuilder()
            .setCode(code)
            .setName(code)
            .setIsOnce(true)
            .build();
        repository.save(MedicationFrequencyMapper.toMedicationFrequencyEntity(spec));
        log.info("登记 HIS 未识别频次，编码 {}", code);
    }

    public StatusCode updateFrequency(MedicationFrequencySpec spec, String actor) {
        return lockExecutor.execute(List.of(LockKeys.medicationFrequencies()), () -> {
            MedicationFrequency frequency =
                repository.findByIdAndIsDeletedFalse(spec.getId()).orElse(null);
            if (frequency == null) return StatusCode.FREQUENCY_NOT_FOUND;
            String code = frequency.getCode();
            boolean codeChanged = !Objects.equals(code, spec.getCode());
            if (codeChanged
                && repository.findByCodeAndIsDeletedFalse(spec.getCode()).isPresent()) {
                return StatusCode.FREQUENCY_ALREADY_EXISTS;
            }
            if (MedicationFrequencyValidator.findViolation(spec).isPresent()) {
                return StatusCode.INVALID_PARAM_VALUE;
            }
            boolean previousNursingSupport =
                Boolean.TRUE.equals(frequency.getSupportNursingOrder());
            boolean newNursingSupport = spec.getSupportNursingOrder() > 0;
            if ((codeChanged || previousNursingSupport != newNursingSupport
                || changesSchedule(frequency, spec)) && nursingOrders.hasFrequencyReference(code)) {
                return StatusCode.NURSING_ORDER_FREQUENCY_IN_USE;
            }
            if ((codeChanged || (previousNursingSupport && !newNursingSupport))
                && nursingTemplates.hasFrequencyReference(code)) {
                return StatusCode.NURSING_ORDER_TEMPLATE_FREQUENCY_IN_USE;
            }
            if (!canWriteForMedicationOrders(frequency, "update", actor)) {
                return StatusCode.FREQUENCY_IN_USE;
            }

            MedicationFrequencyMapper.updateMedicationFrequencyEntity(spec, frequency);
            repository.save(frequency);
            log.info("MedicationFrequency updated: id={}, code={}, name={}, by {}",
                frequency.getId(), frequency.getCode(), frequency.getName(), actor);
            return StatusCode.OK;
        });
    }

    public StatusCode deleteFrequency(int id, String actor) {
        return lockExecutor.execute(List.of(LockKeys.medicationFrequencies()), () -> {
            MedicationFrequency frequency = repository.findByIdAndIsDeletedFalse(id).orElse(null);
            if (frequency == null) return StatusCode.FREQUENCY_NOT_FOUND;
            String code = frequency.getCode();
            if (nursingOrders.hasFrequencyReference(code)) {
                return StatusCode.NURSING_ORDER_FREQUENCY_IN_USE;
            }
            if (nursingTemplates.hasFrequencyReference(code)) {
                return StatusCode.NURSING_ORDER_TEMPLATE_FREQUENCY_IN_USE;
            }
            if (!canWriteForMedicationOrders(frequency, "delete", actor)) {
                return StatusCode.FREQUENCY_IN_USE;
            }

            frequency.setIsDeleted(true);
            frequency.setDeletedBy(actor);
            frequency.setDeletedAt(TimeUtils.getNowUtc());
            repository.save(frequency);
            log.info("MedicationFrequency deleted: id={}, code={}, name={}, by {}",
                frequency.getId(), frequency.getCode(), frequency.getName(), actor);
            return StatusCode.OK;
        });
    }

    public void initializeIfEmpty(List<MedicationFrequencySpec> specs) {
        lockExecutor.execute(List.of(LockKeys.medicationFrequencies()), () -> {
            if (repository.count() == 0) {
                for (MedicationFrequencySpec spec : specs) {
                    Optional<String> violation = MedicationFrequencyValidator.findViolation(spec);
                    if (violation.isPresent()) {
                        throw new IllegalStateException("Invalid medication frequency seed: code="
                            + spec.getCode() + ", reason=" + violation.get());
                    }
                }
                repository.saveAll(specs.stream()
                    .map(MedicationFrequencyMapper::toMedicationFrequencyEntity)
                    .toList());
            }
            return null;
        });
    }

    private static boolean changesSchedule(
        MedicationFrequency frequency, MedicationFrequencySpec spec
    ) {
        MedicationFrequencySpec previous =
            MedicationFrequencyMapper.toMedicationFrequencySpecPB(frequency).orElse(null);
        // 排程依赖频次类型、周期和时点顺序，显示名不参与比较。
        return previous == null
            || previous.getIsOnce() != spec.getIsOnce()
            || previous.getSpecTypeCase() != spec.getSpecTypeCase()
            || !previous.getByWeek().equals(spec.getByWeek())
            || !previous.getByInterval().equals(spec.getByInterval())
            || !previous.getTimeList().equals(spec.getTimeList());
    }

    private boolean canWriteForMedicationOrders(
        MedicationFrequency frequency, String action, String actor
    ) {
        String code = frequency.getCode();
        // 补录医嘱组用空编码表示没有频次。
        if (StrUtils.isBlank(code) || !orderGroupRepository.existsByFreqCode(code)) return true;
        if (protectInUse) return false;

        log.error("Medication frequency referenced by order groups: "
            + "action={}, id={}, code={}, by {}",
            action, frequency.getId(), code, actor);
        return true;
    }

    private final MedicationFrequencyRepository repository;
    private final MedicationOrderGroupRepository orderGroupRepository;
    private final NursingOrderReader nursingOrders;
    private final NursingOrderTemplateReader nursingTemplates;
    private final LockExecutor lockExecutor;
    private final boolean protectInUse;
}
