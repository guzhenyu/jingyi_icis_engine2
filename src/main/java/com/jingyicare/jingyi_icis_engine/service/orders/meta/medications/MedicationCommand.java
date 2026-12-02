package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicalOrder;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MedicationCatalogEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationCatalogRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
public class MedicationCommand {
    public MedicationCommand(
        MedicationCatalogRepository catalogRepo, MedicationTypeRepository typeRepo,
        LockExecutor lockExecutor, MeterRegistry meterRegistry
    ) {
        this.catalogRepo = catalogRepo;
        this.typeRepo = typeRepo;
        this.lockExecutor = lockExecutor;
        this.hisInsertCounter = Counter.builder("jingyi_medication_catalog_his_insert_total")
            .description("HIS 医嘱自动新增并提交的药品目录记录数")
            .register(meterRegistry);
    }

    public Pair<StatusCode, MedicationCatalogEntryPB> addMedication(
        MedicationPB input, String actor
    ) {
        if (StrUtils.isBlank(input.getCode()) && StrUtils.isBlank(input.getName())) {
            return new Pair<>(StatusCode.MEDICATION_CODE_AND_NAME_ARE_BLANK, null);
        }
        MedicationCatalog entry = MedicationMapper.toMedicationCatalogEntity(input);
        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            if (!typeRepo.existsById(entry.getType())) {
                return new Pair<>(StatusCode.MEDICATION_TYPE_NOT_FOUND, null);
            }
            StatusCode keyStatus = checkNewKey(entry, null);
            if (keyStatus != StatusCode.OK) return new Pair<>(keyStatus, null);

            entry.setCreatedAt(TimeUtils.getNowUtc());
            entry.setCreatedBy(actor);
            MedicationCatalog saved = catalogRepo.save(entry);
            return new Pair<>(StatusCode.OK, MedicationMapper.toMedicationCatalogEntryPB(saved));
        });
    }

    public StatusCode updateMedication(long id, MedicationPB input) {
        if (id <= 0) return StatusCode.INVALID_PARAM_VALUE;
        if (StrUtils.isBlank(input.getCode()) && StrUtils.isBlank(input.getName())) {
            return StatusCode.MEDICATION_CODE_AND_NAME_ARE_BLANK;
        }
        MedicationCatalog updated = MedicationMapper.toMedicationCatalogEntity(input);
        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            MedicationCatalog current = catalogRepo.findByIdAndDeletedFalse(id).orElse(null);
            if (current == null) return StatusCode.MEDICATION_NOT_FOUND;
            if (current.getType() != updated.getType() && !typeRepo.existsById(updated.getType())) {
                return StatusCode.MEDICATION_TYPE_NOT_FOUND;
            }
            if (!sameKey(current, updated)) {
                StatusCode keyStatus = checkNewKey(updated, id);
                if (keyStatus != StatusCode.OK) return keyStatus;
            }

            updated.setId(current.getId());
            updated.setCreatedAt(current.getCreatedAt());
            updated.setCreatedBy(current.getCreatedBy());
            updated.setConfirmed(current.isConfirmed());
            updated.setConfirmedBy(current.getConfirmedBy());
            updated.setDeletedBy(current.getDeletedBy());
            updated.setDeletedAt(current.getDeletedAt());
            catalogRepo.save(updated);
            return StatusCode.OK;
        });
    }

    public StatusCode deleteMedication(long id, String actor) {
        if (id <= 0) return StatusCode.INVALID_PARAM_VALUE;
        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            catalogRepo.findByIdAndDeletedFalse(id).ifPresent(entry -> {
                entry.setDeleted(true);
                entry.setDeletedBy(actor);
                entry.setDeletedAt(TimeUtils.getNowUtc());
                catalogRepo.save(entry);
            });
            return StatusCode.OK;
        });
    }

    // 调用方事务须已获取 LockKeys.medications()，把删除检查与插入串行化。
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Boolean> ensureHisMedication(MedicalOrder order) {
        if (StrUtils.isBlank(order.getOrderCode()) || StrUtils.isBlank(order.getOrderName())
            || order.getSpec() == null || order.getDose() == null || order.getDoseUnit() == null) {
            return Optional.of(false);
        }

        MedicationCatalog entry = MedicationMapper.toMedicationCatalogEntity(order);
        Optional<MedicationCatalog> active = findActive(entry);
        if (active.isPresent()) return active.map(MedicationCatalog::isShouldCalculateRate);
        if (existsDeleted(entry)) return Optional.empty();

        entry.setCreatedAt(TimeUtils.getNowUtc());
        catalogRepo.save(entry);
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    hisInsertCounter.increment();
                }
            });
        return Optional.of(false);
    }

    private StatusCode checkNewKey(MedicationCatalog entry, Long currentId) {
        if (findActive(entry).filter(active -> !Objects.equals(active.getId(), currentId))
            .isPresent()) {
            return StatusCode.MEDICATION_ALREADY_EXISTS;
        }
        return existsDeleted(entry) ? StatusCode.MEDICATION_CATALOG_DELETED : StatusCode.OK;
    }

    private Optional<MedicationCatalog> findActive(MedicationCatalog entry) {
        return catalogRepo.findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
            entry.getCode(), entry.getName(), entry.getSpec(), entry.getCompany());
    }

    private boolean existsDeleted(MedicationCatalog entry) {
        return catalogRepo.existsByCodeAndNameAndSpecAndCompanyAndDeletedTrue(
            entry.getCode(), entry.getName(), entry.getSpec(), entry.getCompany());
    }

    private static boolean sameKey(MedicationCatalog current, MedicationCatalog updated) {
        return Objects.equals(current.getCode(), updated.getCode())
            && Objects.equals(current.getName(), updated.getName())
            && Objects.equals(current.getSpec(), updated.getSpec())
            && Objects.equals(current.getCompany(), updated.getCompany());
    }

    private final MedicationCatalogRepository catalogRepo;
    private final MedicationTypeRepository typeRepo;
    private final LockExecutor lockExecutor;
    private final Counter hisInsertCounter;
}
