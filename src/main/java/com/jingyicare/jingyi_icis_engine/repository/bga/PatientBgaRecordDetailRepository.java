package com.jingyicare.jingyi_icis_engine.repository.bga;

import java.util.List;
import java.util.Set;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;

public interface PatientBgaRecordDetailRepository
    extends JpaRepository<PatientBgaRecordDetail, Long> {
    List<PatientBgaRecordDetail> findByRecordIdAndIsDeletedFalse(Long recordId);
    List<PatientBgaRecordDetail> findByRecordIdAndMonitoringParamCodeInAndIsDeletedFalse(
        long recordId, Set<String> codes);
    List<PatientBgaRecordDetail> findByRecordIdInAndIsDeletedFalse(List<Long> recordIds);
}
