package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.qcs.PathogenQcRepository.Execution;
import com.jingyicare.jingyi_icis_engine.repository.qcs.PathogenQcRepository.Sample;
import com.jingyicare.jingyi_icis_engine.service.qcs.PathogenCalc.*;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

final class PathogenQcMapper {
    private PathogenQcMapper() {}

    static MedicationExecutionDayEntryPB toExecutionPB(Execution row, LocalDateTime start) {
        MedicationExecutionDayEntryPB.Builder entry = MedicationExecutionDayEntryPB.newBuilder()
            .setExecutionId(row.getExecutionId()).setOrderGroupId(row.getGroupId())
            .setAdministrationRouteCode(row.getRouteCode())
            .setAdministrationRouteName(Objects.toString(row.getRouteName(), ""))
            .setStartTimeIso8601(TimeUtils.toIso8601StringWithNanos(start, "UTC"));
        if (row.getDosage() != null && !row.getDosage().isBlank()) {
            MedicationDosageGroupPB actual = ProtoUtils.decodeDosageGroup(row.getDosage());
            if (actual == null) throw new InvalidData();
            entry.setEffectiveDosageGroup(actual);
        }
        return entry.build();
    }

    static IcuQcPatientMetricDetailPB toDetailPB(PatientRecord patient, Dose dose,
        LocalDateTime inPeriod, Test test, QcBucket bucket) {
        Finding finding = test == null ? Finding.UNKNOWN : test.finding();
        String zone = bucket.zoneId();
        boolean hit = finding == Finding.BEFORE;
        IcuQcPathogenEvidencePB.Builder info = IcuQcPathogenEvidencePB.newBuilder()
            .setAntibioticName(dose.order().getOrderName())
            .setAntibioticOrderId(dose.order().getOrderId())
            .setExecutionId(dose.entry().getExecutionId())
            .setRouteCode(dose.entry().getAdministrationRouteCode())
            .setRouteName(dose.entry().getAdministrationRouteName())
            .setFirstDoseIso8601(TimeUtils.toIso8601StringWithNanos(dose.time(), zone))
            .setPurposePending(true).setTestPending(finding.pending).setTestFinding(finding.text);
        if (test != null) {
            Sample row = test.row();
            info.setTestName(test.name()).setReportId(row.getReportId())
                .setTestRequestId(Objects.toString(row.getOrderId(), ""))
                .setResultId(row.getResultId())
                .setTestOrderIso8601(TimeUtils.toIso8601StringWithNanos(test.ordered(), zone))
                .setCollectionIso8601(TimeUtils.toIso8601StringWithNanos(row.getCollected(), zone));
        }
        return IcuQcPatientMetricDetailPB.newBuilder()
            .setPatient(QcMapper.toPatientPB(patient, bucket))
            .setIsInNumerator(hit).setShownInNumerator(hit).setIsInDenominator(true)
            .setNumeratorTimeIso8601(hit ? info.getCollectionIso8601() : "")
            .setDenominatorTimeIso8601(TimeUtils.toIso8601StringWithNanos(inPeriod, zone))
            .setPathogen(info).build();
    }
}
