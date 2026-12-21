package com.jingyicare.jingyi_icis_engine.repository.patients;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jingyicare.jingyi_icis_engine.entity.patients.ReadmissionHistory;

public interface ReadmissionHistoryRepository extends JpaRepository<ReadmissionHistory, Integer> {
    List<ReadmissionHistory> findByPatientId(Long patientId);

    List<ReadmissionHistory> findByPatientIdInOrderByIcuDischargeTimeAscIdAsc(
        List<Long> patientIds);
}
