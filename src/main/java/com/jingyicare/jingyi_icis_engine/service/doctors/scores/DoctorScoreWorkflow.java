package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import org.springframework.stereotype.Service;

import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.DoctorFactorService;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 五种量表共用的查询授权、预览、计分与提交流程。类型由路由指定。 */
@Service
@RequiredArgsConstructor
public class DoctorScoreWorkflow {
    public static final class RequestFailure extends RuntimeException {
        RequestFailure(StatusCode code) {
            this.code = code;
        }
        public StatusCode code() {
            return code;
        }

        private final StatusCode code;
    }

    private PatientRecord checkPatient(long pid) {
        CurrentAccount user = users.getCurrentAccount();
        if (user == null) throw new RequestFailure(StatusCode.ACCOUNT_NOT_FOUND);
        PatientRecord patient = patients.findById(pid)
            .orElseThrow(() -> new RequestFailure(StatusCode.PATIENT_NOT_FOUND));
        if (!users.canAccessDept(user, patient.getDeptId())) {
            throw new RequestFailure(StatusCode.NO_PERMISSION_TO_OPERATE);
        }
        return patient;
    }

    public DoctorScoreEntry list(DoctorScoreType type, long pid, String from, String to, int limit) {
        checkPatient(pid);
        LocalDateTime start = TimeUtils.fromIso8601String(from, "UTC");
        LocalDateTime end = TimeUtils.fromIso8601String(to, "UTC");
        if ((!from.isBlank() && start == null) || (!to.isBlank() && end == null)
            || (start != null && end != null && end.isBefore(start))) {
            throw new RequestFailure(StatusCode.INVALID_TIME_RANGE);
        }
        return reader.list(type.code(), pid, start, end, limit);
    }

    public record Preview(Message score, DoctorScoreAssessmentPB status,
                           List<DoctorFactorEvidencePB> evidence, String start, String end) {}

    public Preview preview(DoctorScoreType type, long pid, String start, String end, String scoredAt,
                            Message input, List<String> skip, boolean calculateOnly) {
        PatientRecord patient = checkPatient(pid);
        DoctorFactorService.Result facts;
        if (calculateOnly) {
            EvaluationWindow window = EvaluationWindow.resolve(type.code(), patient, start, end,
                scoredAt, TimeUtils.getNowUtc(), ZoneId.of(config.getZoneId()));
            facts = new DoctorFactorService.Result(input, List.of(),
                EvaluationWindow.iso(window.start()), EvaluationWindow.iso(window.end()));
        } else {
            facts = factors.fill(type.code(), patient, start, end, scoredAt, input, skip);
        }
        DoctorScoreCalculator.Result result = calculator.calculate(type.code(), facts.score());
        return new Preview(result.score(), result.assessment(), facts.evidence(),
            facts.evalStart(), facts.evalEnd());
    }

    /** 正式保存只使用本次提交值。取数、预览和重算均不得产生评分写入。 */
    public Pair<ReturnCode, Long> save(DoctorScoreType type, Long pid, Long id, String time,
                                        String start, String end, Message score,
                                        List<String> confirmed, String expectedVersion) {
        return writer.save(type.code(), pid, id, time, start, end, score, confirmed, expectedVersion);
    }

    public ReturnCode delete(DoctorScoreType type, long id, String expectedVersion) {
        return writer.delete(type.code(), id, expectedVersion);
    }

    public DiseaseItemDetailsPB details(DoctorScoreType type, long pid, String code,
                                        String from, String to) {
        return factors.details(type.code(), checkPatient(pid), code, from, to);
    }

    private final Config config;
    private final UserQuery users;
    private final PatientReader patients;
    private final DoctorFactorService factors;
    private final DoctorScoreCalculator calculator;
    private final DoctorScoreReader reader;
    private final DoctorScoreWriter writer;
}
