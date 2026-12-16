package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;

/** 只比较医生可修改的事实。重算所得分值、显示文本、签名和规则版本不代表医生修改。 */
final class DoctorScoreAnswers {
    private DoctorScoreAnswers() {}

    static boolean unchanged(DoctorScore row, LocalDateTime at, LocalDateTime start,
                             LocalDateTime end, Message submitted) {
        if (!row.getScoreTime().equals(at) || !Objects.equals(row.getEvalStartAt(), start)
            || !Objects.equals(row.getEvalEndAt(), end)) {
            return false;
        }
        DoctorScoreAssessmentPB stored = DoctorScoreMapper.decode(row.getAssessmentPb());
        Message original = switch (stored.getDetailCase()) {
            case APACHE_II -> stored.getApacheIi();
            case SOFA -> stored.getSofa();
            case VTE_CAPRINI -> stored.getVteCaprini();
            case VTE_PADUA -> stored.getVtePadua();
            default -> throw new IllegalStateException("原评分缺少明细");
        };
        return inputs(original).equals(inputs(submitted));
    }

    private static Message inputs(Message value) {
        Message.Builder facts = value.newBuilderForType();
        if (value instanceof ApacheIIScorePB apache) {
            ApacheIIScorePB.Builder target = (ApacheIIScorePB.Builder) facts;
            if (apache.hasAge()) target.setAge(apache.getAge());
            if (apache.hasIsOperative()) target.setIsOperative(apache.getIsOperative());
            if (apache.hasIsEmergencyOperation()) {
                target.setIsEmergencyOperation(apache.getIsEmergencyOperation());
            }
            target.setMortalityFactorCode(apache.getMortalityFactorCode());
        } else if (value instanceof VTECapriniScorePB caprini) {
            ((VTECapriniScorePB.Builder) facts).addAllEvent(caprini.getEventList().stream()
                .sorted(Comparator.comparing(CapriniEventPB::getEventKey)).toList());
        }
        for (FieldDescriptor field : value.getDescriptorForType().getFields()) {
            if (!DoctorScoreCatalog.isFactorGroup(field)) continue;
            List<DoctorScoreFactorPB> factors = IntStream.range(0, value.getRepeatedFieldCount(field))
                .mapToObj(i -> (DoctorScoreFactorPB) value.getRepeatedField(field, i))
                .filter(f -> !f.getCode().equals("non_operative_or_emergency_surgery"))
                .map(f -> f.toBuilder().clearScore().clearValueStr().build())
                .sorted(Comparator.comparing(DoctorScoreFactorPB::getCode)).toList();
            facts.setField(field, factors);
        }
        return facts.build();
    }
}
