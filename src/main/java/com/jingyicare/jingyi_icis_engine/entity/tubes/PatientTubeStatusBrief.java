package com.jingyicare.jingyi_icis_engine.entity.tubes;

import java.time.LocalDateTime;

public interface PatientTubeStatusBrief {
    Integer getStatusId();
    String getTubeName();
    String getStatusName();
    LocalDateTime getRecordedAt();
    String getValue();
}
