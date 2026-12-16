package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.ApacheIIScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreAssessmentPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreFactorPB;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DoctorScoreRepository;

/** 批量读取已保存的评分事实，每条只解码一次。统计时段与首份记录的选择由质控负责。 */
@Service
@RequiredArgsConstructor
public class DoctorScoreQcReader {
    public record ApacheScore(
        LocalDateTime scoreTime, int totalScore, Float predictedMortalityRate
    ) {}

    public record VteExecution(String type, LocalDateTime time) {}

    /** 质控遇到损坏记录时终止本次统计，不跳过或按零分处理。 */
    public static final class InvalidData extends IllegalStateException {
        private InvalidData(RuntimeException cause) {
            super("医生评分数据异常，请核对后重新统计", cause);
        }
    }

    public Map<Long, List<ApacheScore>> apacheScores(List<Long> pids) {
        if (pids.isEmpty()) return Map.of();
        Map<Long, List<ApacheScore>> result = new HashMap<>();
        for (DoctorScore row : scores.findByPidInAndTypeInAndIsDeletedFalse(
            pids, List.of(DoctorScoreType.APACHE.code()))) {
            DoctorScoreAssessmentPB detail = checked(row);
            // 旧评分未记录完整性，沿用当时保存的总分与病死率。
            if (Boolean.FALSE.equals(row.getComplete())) continue;
            ApacheIIScorePB apache = detail.getApacheIi();
            Float mortality = apache.hasPredictedMortalityRate()
                ? apache.getPredictedMortalityRate() : null;
            result.computeIfAbsent(row.getPid(), ignored -> new ArrayList<>())
                .add(new ApacheScore(row.getScoreTime(), row.getTotalScore(), mortality));
        }
        return result;
    }

    public Map<Long, List<VteExecution>> vteExecutions(List<Long> pids) {
        if (pids.isEmpty()) return Map.of();
        Map<Long, List<VteExecution>> result = new HashMap<>();
        for (DoctorScore row : scores.findByPidInAndTypeInAndIsDeletedFalse(pids, VTE_TYPES)) {
            DoctorScoreAssessmentPB detail = checked(row);
            // 实际执行独立于风险评分是否完整。未执行、仅计划或不便评估均不构成执行证据。
            List<DoctorScoreFactorPB> actions = detail.hasVtePadua()
                ? detail.getVtePadua().getPreventionExecutionList()
                : detail.getVteCaprini().getPreventionExecutionList();
            if (actions.stream().noneMatch(DoctorScoreQcReader::executed)) continue;
            String source = switch (DoctorScoreType.fromCode(row.getType())) {
                case CAPRINI -> "vte_caprini";
                case CAPRINI_2013 -> "vte_caprini_2013";
                case PADUA -> "vte_padua";
                default -> throw new IllegalStateException("未知的静脉血栓风险评分类型");
            };
            result.computeIfAbsent(row.getPid(), ignored -> new ArrayList<>())
                .add(new VteExecution(source, row.getScoreTime()));
        }
        return result;
    }

    private static boolean executed(DoctorScoreFactorPB factor) {
        return factor.hasValue() && factor.getValue().getBoolVal() && switch (factor.getCode()) {
            case "prevention_anticoagulant_only_exec", "prevention_physical_only_exec",
                "prevention_anticoagulant_physical_exec" -> true;
            default -> false;
        };
    }

    private static DoctorScoreAssessmentPB checked(DoctorScore row) {
        try {
            return DoctorScoreMapper.checkedAssessment(row);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new InvalidData(e);
        }
    }

    private static final List<String> VTE_TYPES = List.of(
        DoctorScoreType.CAPRINI.code(), DoctorScoreType.CAPRINI_2013.code(),
        DoctorScoreType.PADUA.code());
    private final DoctorScoreRepository scores;
}
