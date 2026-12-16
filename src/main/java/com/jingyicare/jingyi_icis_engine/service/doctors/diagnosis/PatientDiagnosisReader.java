package com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.PatientDiagnosis;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ConfirmedDiseasePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ExcludedDiseasePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.DiseaseMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.doctors.PatientDiagnosisRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisRules.Period;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 列表按诊断所属科室筛选，确诊和排除分别使用各自的事件时间。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PatientDiagnosisReader {
    public StatusCode checkDepartment(long pid, String dept) {
        PatientRecord patient = patients.findById(pid).orElse(null);
        if (patient == null) return StatusCode.PATIENT_NOT_FOUND;
        if (StrUtils.isBlank(patient.getDeptId())) return StatusCode.PATIENT_DEPT_ID_NOT_FOUND;
        return patient.getDeptId().equals(dept) ? StatusCode.OK : StatusCode.PATIENT_DEPT_MISMATCH;
    }

    public PatientDiagnosis find(long id) {
        return diagnoses.findById(id).orElse(null);
    }

    public List<ConfirmedDiseasePB> confirmed(String dept, String search, Period period) {
        return rows(dept, search, period, false).stream().map(row -> ConfirmedDiseasePB.newBuilder()
            .setId(row.record().getId()).setPatientMrn(row.mrn()).setPatientName(row.name())
            .setDiseaseName(row.disease()).setConfirmedAtIso8601(row.confirmedAt())
            .setConfirmedByAccountName(row.record().getConfirmedByAccountName()).build()
        ).toList();
    }

    public List<ExcludedDiseasePB> excluded(String dept, String search, Period period) {
        return rows(dept, search, period, true).stream().map(row -> ExcludedDiseasePB.newBuilder()
            .setId(row.record().getId()).setPatientMrn(row.mrn()).setPatientName(row.name())
            .setDiseaseName(row.disease()).setConfirmedAtIso8601(row.confirmedAt())
            .setConfirmedByAccountName(row.record().getConfirmedByAccountName())
            .setExcludedAtIso8601(TimeUtils.toIso8601String(row.record().getDeletedAt(),
                config.getZoneId()))
            .setExcludedByAccountName(Objects.toString(row.record().getDeletedByAccountName(), ""))
            .build()
        ).toList();
    }

    private record Row(PatientDiagnosis record, String mrn, String name, String disease,
                       String confirmedAt) {}

    private List<Row> rows(String dept, String search, Period period, boolean excluded) {
        List<PatientDiagnosis> records = excluded
            ? diagnoses.findByDeletedAtBetweenAndIsDeletedTrue(period.start(), period.end())
            : diagnoses.findByConfirmedAtBetweenAndIsDeletedFalse(period.start(), period.end());
        Function<PatientDiagnosis, LocalDateTime> event = excluded
            ? PatientDiagnosis::getDeletedAt : PatientDiagnosis::getConfirmedAt;
        List<PatientDiagnosis> filtered = records.stream()
            .filter(row -> StrUtils.isBlank(dept) || dept.equals(row.getDeptId()))
            .sorted(Comparator.comparing(event).reversed()).toList();
        Map<Long, PatientRecord> byId = patients.findByIds(
            filtered.stream().map(PatientDiagnosis::getPid).toList());
        List<Row> rows = new ArrayList<>();
        for (PatientDiagnosis record : filtered) {
            PatientRecord patient = byId.get(record.getPid());
            DiseaseMetaPB meta = rules.disease(record.getDiseaseCode());
            if (patient == null || meta == null) continue;
            String mrn = Objects.toString(patient.getHisMrn(), "");
            String name = Objects.toString(patient.getIcuName(), "");
            if (!StrUtils.isBlank(search) && !mrn.contains(search) && !name.contains(search)) {
                continue;
            }
            rows.add(new Row(record, mrn, name, meta.getName(),
                TimeUtils.toIso8601String(record.getConfirmedAt(), config.getZoneId())));
        }
        return rows;
    }

    private final ConfigProtoService config;
    private final DiagnosisRules rules;
    private final PatientReader patients;
    private final PatientDiagnosisRepository diagnoses;
}
