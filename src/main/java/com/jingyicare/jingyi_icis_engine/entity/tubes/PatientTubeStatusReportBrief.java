package com.jingyicare.jingyi_icis_engine.entity.tubes;

import java.time.LocalDateTime;

import lombok.Value;

@Value
public class PatientTubeStatusReportBrief {
    Long tubeRecordId;
    String tubeName;
    String statusName;
    LocalDateTime recordedAt;
    String value;
    Long statusRecordId;
}
