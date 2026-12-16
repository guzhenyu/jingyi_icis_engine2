package com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.PatientDiagnosis;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ConfirmDiseaseReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ExcludeDiseaseReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.DiseaseMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.doctors.PatientDiagnosisJdbc;
import com.jingyicare.jingyi_icis_engine.repository.doctors.PatientDiagnosisRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisRules.Issue;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisRules.Period;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 确诊按患者串行，排除先定位诊断所属患者，取得同一把锁后重新核对。 */
@Service
@RequiredArgsConstructor
public class PatientDiagnosisWriter {
    public record Confirmation(ReturnCode status, long id) {}

    public Confirmation confirm(ConfirmDiseaseReq request) {
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return failure(StatusCode.ACCOUNT_NOT_FOUND);
        long pid = request.getPid();
        if (pid <= 0) return failure(StatusCode.PATIENT_NOT_FOUND);
        return locks.execute(List.of(LockKeys.patientDiagnosis(pid)), () -> {
            PatientRecord patient = patients.findById(pid).orElse(null);
            if (patient == null) return failure(StatusCode.PATIENT_NOT_FOUND);
            if (StrUtils.isBlank(patient.getDeptId())) {
                return failure(StatusCode.PATIENT_DEPT_ID_NOT_FOUND);
            }

            String code = request.getDisease().getCode();
            DiseaseMetaPB meta = rules.disease(code);
            if (meta == null) return failure(StatusCode.DISEASE_CODE_NOT_FOUND);
            Issue issue = rules.validate(meta, request.getDisease());
            if (issue != null) {
                ReturnCode error = config.getReturnCode(issue.code()).toBuilder()
                    .setMsg(issue.message()).build();
                return new Confirmation(error, 0);
            }

            LocalDateTime at = TimeUtils.fromIso8601String(request.getConfirmedAtIso8601(), "UTC");
            if (at == null) return failure(StatusCode.INVALID_TIME_FORMAT);
            Period period = Period.parse(request.getStartTimeIso8601(), request.getEndTimeIso8601(),
                at, at);
            if (period.status() != StatusCode.OK) return failure(period.status());

            // 已排除的诊断仍占用原键。重复请求返回原 ID，不覆盖原有确认或排除信息。
            PatientDiagnosis previous = diagnoses.findByPidAndDiseaseCodeAndConfirmedAt(
                pid, code, at).orElse(null);
            if (previous != null) {
                return new Confirmation(
                    config.getReturnCode(StatusCode.PATIENT_DISEASE_ALREADY_CONFIRMED),
                    previous.getId());
            }
            PatientDiagnosis saved = diagnoses.save(PatientDiagnosis.builder()
                .pid(pid).deptId(patient.getDeptId()).diseaseCode(code)
                .diseasePbtxt(ProtoUtils.encodeDisease(request.getDisease()))
                .evalStartAt(period.start()).evalEndAt(period.end())
                .confirmedBy(account.autoAcctId()).confirmedByAccountName(account.acctName())
                .confirmedAt(at).isDeleted(false)
                .modifiedBy(account.autoAcctId()).modifiedAt(TimeUtils.getNowUtc()).build());
            return new Confirmation(config.getReturnCode(StatusCode.OK), saved.getId());
        });
    }

    public ReturnCode exclude(ExcludeDiseaseReq request) {
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return config.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND);
        LocalDateTime at = TimeUtils.fromIso8601String(request.getExcludedAtIso8601(), "UTC");
        if (at == null) return config.getReturnCode(StatusCode.INVALID_TIME_FORMAT);

        long id = request.getId();
        ReturnCode missing = config.getReturnCode(StatusCode.PATIENT_DISEASE_NOT_CONFIRMED);
        if (id <= 0) return missing;
        return locks.executePlannedIfPresent(
            () -> {
                Long pid = PatientDiagnosisJdbc.pid(jdbc, id);
                return pid == null || pid <= 0 ? null : pid;
            },
            pid -> List.of(LockKeys.patientDiagnosis(pid)),
            pid -> pid.equals(PatientDiagnosisJdbc.pid(jdbc, id)),
            pid -> {
                PatientDiagnosis diagnosis = diagnoses.findById(id).orElse(null);
                if (diagnosis == null || !pid.equals(diagnosis.getPid())) return missing;
                if (diagnosis.getIsDeleted()) {
                    return config.getReturnCode(StatusCode.PATIENT_DISEASE_ALREADY_EXCLUDED);
                }
                // 历史确诊按当时的科室归档，患者转科后排除也不重写科室。
                diagnosis.setIsDeleted(true);
                diagnosis.setDeletedBy(account.autoAcctId());
                diagnosis.setDeletedByAccountName(account.acctName());
                diagnosis.setDeletedAt(at);
                diagnosis.setModifiedBy(account.autoAcctId());
                diagnosis.setModifiedAt(TimeUtils.getNowUtc());
                diagnoses.save(diagnosis);
                return config.getReturnCode(StatusCode.OK);
            }, missing);
    }

    private Confirmation failure(StatusCode code) {
        return new Confirmation(config.getReturnCode(code), 0);
    }

    private final ConfigProtoService config;
    private final DiagnosisRules rules;
    private final UserQuery users;
    private final PatientReader patients;
    private final PatientDiagnosisRepository diagnoses;
    private final LockExecutor locks;
    private final JdbcTemplate jdbc;
}
