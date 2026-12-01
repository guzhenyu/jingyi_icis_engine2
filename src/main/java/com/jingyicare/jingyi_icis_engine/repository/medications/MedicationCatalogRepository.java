package com.jingyicare.jingyi_icis_engine.repository.medications;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;

public interface MedicationCatalogRepository extends JpaRepository<MedicationCatalog, Long> {
    boolean existsByCodeAndNameAndSpecAndCompany(
        String code, String name, String spec, String company
    );

    boolean existsByCodeAndNameAndSpecAndCompanyAndIdNot(
        String code, String name, String spec, String company, Long id
    );

    boolean existsByType(Integer type);
}
