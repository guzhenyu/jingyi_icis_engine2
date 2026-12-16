package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecordDetail;

public interface PatientBgaRecordDetailRepository
    extends JpaRepository<PatientBgaRecordDetail, Long> {
    List<PatientBgaRecordDetail> findByRecordIdAndIsDeletedFalse(Long recordId);
    List<PatientBgaRecordDetail> findByRecordIdInAndIsDeletedFalse(List<Long> recordIds);
}
