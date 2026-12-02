package com.jingyicare.jingyi_icis_engine.repository.medications;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;

public interface MedicationCatalogRepository extends JpaRepository<MedicationCatalog, Long> {
    List<MedicationCatalog> findAllByDeletedFalse();

    Optional<MedicationCatalog> findByIdAndDeletedFalse(Long id);

    Optional<MedicationCatalog> findByCodeAndNameAndSpecAndCompanyAndDeletedFalse(
        String code, String name, String spec, String company
    );

    boolean existsByCodeAndNameAndSpecAndCompanyAndDeletedTrue(
        String code, String name, String spec, String company
    );

    boolean existsByType(Integer type);
}
