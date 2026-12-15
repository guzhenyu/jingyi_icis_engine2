package com.jingyicare.jingyi_icis_engine.service.monitorings.records.query;

import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;

/** 观察与出入量共用的患者、科室、操作者和补写选项。 */
public record RecordQueryContext(
    long pid, String deptId, String accountId, MonitoringRecordPreparationPB preparation
) {
    public RecordQueryContext {
        Objects.requireNonNull(deptId);
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(preparation);
    }

    public static final MonitoringRecordPreparationPB MEDICATION_ONLY =
        MonitoringRecordPreparationPB.newBuilder().setSyncMedicationIntake(true).build();
}
