package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeAttr;

public interface PatientTubeAttrRepository extends JpaRepository<PatientTubeAttr, Long> {
    List<PatientTubeAttr> findByPatientTubeRecordId(Long patientTubeRecordId);

    List<PatientTubeAttr> findByPatientTubeRecordIdIn(List<Long> recordIds);
}
