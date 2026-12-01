package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import java.util.List;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationCatalogRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
public class MedicationCommand {
    public MedicationCommand(
        MedicationCatalogRepository catalogRepo, MedicationTypeRepository typeRepo,
        LockExecutor lockExecutor
    ) {
        this.catalogRepo = catalogRepo;
        this.typeRepo = typeRepo;
        this.lockExecutor = lockExecutor;
    }

    public StatusCode addMedication(MedicationPB input, String actor) {
        if (StrUtils.isBlank(input.getCode()) && StrUtils.isBlank(input.getName())) {
            return StatusCode.MEDICATION_CODE_AND_NAME_ARE_BLANK;
        }
        MedicationCatalog entry = MedicationMapper.toMedicationCatalogEntity(input);
        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            if (!typeRepo.existsById(entry.getType())) return StatusCode.MEDICATION_TYPE_NOT_FOUND;
            if (catalogRepo.existsByCodeAndNameAndSpecAndCompany(
                entry.getCode(), entry.getName(), entry.getSpec(), entry.getCompany()
            )) {
                return StatusCode.MEDICATION_ALREADY_EXISTS;
            }

            entry.setCreatedAt(TimeUtils.getNowUtc());
            entry.setCreatedBy(actor);
            catalogRepo.save(entry);
            return StatusCode.OK;
        });
    }

    public StatusCode updateMedication(long id, MedicationPB input) {
        if (id <= 0) return StatusCode.INVALID_PARAM_VALUE;
        if (StrUtils.isBlank(input.getCode()) && StrUtils.isBlank(input.getName())) {
            return StatusCode.MEDICATION_CODE_AND_NAME_ARE_BLANK;
        }
        MedicationCatalog updated = MedicationMapper.toMedicationCatalogEntity(input);
        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            MedicationCatalog current = catalogRepo.findById(id).orElse(null);
            if (current == null) return StatusCode.MEDICATION_NOT_FOUND;
            if (current.getType() != updated.getType() && !typeRepo.existsById(updated.getType())) {
                return StatusCode.MEDICATION_TYPE_NOT_FOUND;
            }
            if (catalogRepo.existsByCodeAndNameAndSpecAndCompanyAndIdNot(
                updated.getCode(), updated.getName(), updated.getSpec(), updated.getCompany(), id
            )) {
                return StatusCode.MEDICATION_ALREADY_EXISTS;
            }

            updated.setId(current.getId());
            updated.setCreatedAt(current.getCreatedAt());
            updated.setCreatedBy(current.getCreatedBy());
            updated.setConfirmed(current.isConfirmed());
            updated.setConfirmedBy(current.getConfirmedBy());
            catalogRepo.save(updated);
            return StatusCode.OK;
        });
    }

    public StatusCode deleteMedication(long id) {
        if (id <= 0) return StatusCode.INVALID_PARAM_VALUE;
        return lockExecutor.execute(List.of(LockKeys.medications()), () -> {
            catalogRepo.findById(id).ifPresent(catalogRepo::delete);
            return StatusCode.OK;
        });
    }

    private final MedicationCatalogRepository catalogRepo;
    private final MedicationTypeRepository typeRepo;
    private final LockExecutor lockExecutor;
}
