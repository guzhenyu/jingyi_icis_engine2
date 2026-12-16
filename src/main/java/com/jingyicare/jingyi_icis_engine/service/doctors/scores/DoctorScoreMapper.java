package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 统一表保存完整原始评分。历史读取不依赖当前规则、因子字典或自动取数。 */
@Component
@RequiredArgsConstructor
public class DoctorScoreMapper {
    public static DoctorScoreAssessmentPB decode(String value) {
        try {
            return DoctorScoreAssessmentPB.parseFrom(Base64.getDecoder().decode(value));
        } catch (IllegalArgumentException | InvalidProtocolBufferException e) {
            throw new IllegalStateException("医生评分存储内容损坏", e);
        }
    }

    static DoctorScore.DoctorScoreBuilder toScoreEntity(
        DoctorScoreType type, Message score, DoctorScoreAssessmentPB assessment
    ) {
        DoctorScoreAssessmentPB.Builder data = assessment.toBuilder().clearDetail();
        switch (type) {
            case APACHE -> data.setApacheIi((ApacheIIScorePB) score);
            case SOFA -> data.setSofa((SOFAScorePB) score);
            case CAPRINI, CAPRINI_2013 -> data.setVteCaprini((VTECapriniScorePB) score);
            case PADUA -> data.setVtePadua((VTEPaduaScorePB) score);
        }
        DoctorScoreAssessmentPB value = data.build();
        return DoctorScore.builder().type(type.code()).totalScore(total(value))
            .complete(value.hasComplete() ? value.getComplete() : null)
            .assessmentPb(Base64.getEncoder().encodeToString(value.toByteArray()));
    }

    private static int total(DoctorScoreAssessmentPB value) {
        return switch (value.getDetailCase()) {
            case APACHE_II -> value.getApacheIi().getApacheIiScore();
            case SOFA -> value.getSofa().getSofaScore();
            case VTE_CAPRINI -> value.getVteCaprini().getTotalScore();
            case VTE_PADUA -> value.getVtePadua().getTotalScore();
            default -> throw new IllegalStateException("医生评分缺少明细");
        };
    }

    /** 页面、快照和质控共用同一条存储校验路径，避免错误分支的默认值参与统计。 */
    static DoctorScoreAssessmentPB checkedAssessment(DoctorScore row) {
        if (row.getAssessmentPb() == null || row.getTotalScore() == null) {
            throw new IllegalStateException("医生评分缺少明细或总分");
        }
        DoctorScoreType type = DoctorScoreType.fromCode(row.getType());
        DoctorScoreAssessmentPB data = decode(row.getAssessmentPb());
        boolean matches = switch (type) {
            case APACHE -> data.hasApacheIi();
            case SOFA -> data.hasSofa();
            case CAPRINI, CAPRINI_2013 -> data.hasVteCaprini();
            case PADUA -> data.hasVtePadua();
        };
        Boolean complete = data.hasComplete() ? data.getComplete() : null;
        if (!matches || total(data) != row.getTotalScore()
            || !Objects.equals(complete, row.getComplete())) {
            throw new IllegalStateException("医生评分汇总与明细不一致");
        }
        return data;
    }

    void append(DoctorScore row, /* OUT */ DoctorScoreEntry.Builder target) {
        DoctorScoreAssessmentPB data = checkedAssessment(row);
        DoctorScoreType type = DoctorScoreType.fromCode(row.getType());
        // 对外由 score 字段携带详情，assessment 只携带确认状态及版本。
        DoctorScoreAssessmentPB summary = data.toBuilder().clearDetail().build();
        String version = DoctorScoreRevision.of(row);
        String at = time(row.getScoreTime());
        String name = Objects.toString(row.getScoredByAccountName(), "");
        String start = time(row.getEvalStartAt());
        String end = time(row.getEvalEndAt());
        switch (type) {
            case APACHE -> target.addApacheIiBuilder()
                .setVersion(version)
                .setId(row.getId()).setPid(row.getPid()).setScoredAtIso8601(at)
                .setScoredBy(row.getScoredBy()).setScoredByAccountName(name)
                .setEvalStartAtIso8601(start).setEvalEndAtIso8601(end)
                .setCreatedAtIso8601(time(row.getCreatedAt()))
                .setModifiedAtIso8601(time(row.getModifiedAt()))
                .setScore(data.getApacheIi()).setAssessment(summary);
            case SOFA -> target.addSofaBuilder()
                .setVersion(version)
                .setId(row.getId()).setPid(row.getPid()).setScoredAtIso8601(at)
                .setScoredBy(row.getScoredBy()).setScoredByAccountName(name)
                .setEvalStartAtIso8601(start).setEvalEndAtIso8601(end)
                .setCreatedAtIso8601(time(row.getCreatedAt()))
                .setModifiedAtIso8601(time(row.getModifiedAt()))
                .setScore(data.getSofa()).setAssessment(summary);
            case CAPRINI, CAPRINI_2013 -> (type == DoctorScoreType.CAPRINI
                ? target.addVteCapriniBuilder() : target.addVteCaprini2013Builder())
                .setVersion(version)
                .setId(row.getId()).setPid(row.getPid()).setScoredAtIso8601(at)
                .setScoredBy(row.getScoredBy()).setScoredByAccountName(name)
                .setEvalStartAtIso8601(start).setEvalEndAtIso8601(end)
                .setScore(data.getVteCaprini()).setAssessment(summary);
            case PADUA -> target.addVtePaduaBuilder()
                .setVersion(version)
                .setId(row.getId()).setPid(row.getPid()).setScoredAtIso8601(at)
                .setScoredBy(row.getScoredBy()).setScoredByAccountName(name)
                .setEvalStartAtIso8601(start).setEvalEndAtIso8601(end)
                .setScore(data.getVtePadua()).setAssessment(summary);
        }
    }

    private String time(LocalDateTime value) {
        if (value == null) return "";
        if (value.getSecond() == 0 && value.getNano() == 0) {
            return TimeUtils.toIso8601String(value, config.getZoneId());
        }
        return TimeUtils.toIso8601StringWithNanos(value, config.getZoneId());
    }

    private final Config config;
}
