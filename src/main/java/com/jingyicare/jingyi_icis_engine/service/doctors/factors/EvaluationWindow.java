package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** UTC 半开窗口。评估终点与当下能看到什么检验结果是两件事。 */
public record EvaluationWindow(LocalDateTime start, LocalDateTime end,
    LocalDateTime scoredAt, LocalDateTime previewAt) {
    public static EvaluationWindow resolve(String type, PatientRecord patient, String from,
        String to, String scored, LocalDateTime now, ZoneId zone) {
        LocalDateTime admission = patient.getAdmissionTime();
        if (admission == null) throw new IllegalArgumentException("缺少患者入科时间");
        LocalDateTime score = parse(scored);
        LocalDateTime discharge = patient.getDischargeTime();
        // 历史患者回看时，未指定评分时刻的查询默认截止到出科。
        if (score == null) score = discharge != null && discharge.isBefore(now) ? discharge : now;
        // 评分时刻决定年龄和快照归日。自选窗口有效也不能让未来的年龄提前生效。
        if (score.isBefore(admission)) throw new IllegalArgumentException("评分时间不能早于入科时间");
        if (score.isAfter(now)) throw new IllegalArgumentException("评分时间不能晚于当前时间");
        if (discharge != null && score.isAfter(discharge)) {
            throw new IllegalArgumentException("事后补录请选择入科至出科之间的评分时间");
        }
        LocalDateTime start = parse(from);
        LocalDateTime end = parse(to);
        if ((start == null) != (end == null)) throw new IllegalArgumentException("请完整填写评估起止时间");
        boolean initial = score.equals(admission)
            && (start == null || start.equals(admission) && end.equals(admission));
        if (start == null) {
            switch (type) {
                case "ApacheII" -> {
                    start = admission;
                    end = start.plusHours(24);
                }
                case "Sofa" -> {
                    end = score;
                    start = end.minusHours(24);
                }
                case "Caprini", "Caprini2013", "Padua" -> {
                    end = score;
                    start = monthBefore(score, zone);
                }
                default -> throw new IllegalArgumentException("未知医生评分类型");
            }
        }
        if (start.isBefore(admission)) start = admission;
        if (discharge != null && end.isAfter(discharge)) end = discharge;
        if (end.isAfter(now)) end = now;
        if (List.of("Caprini", "Caprini2013", "Padua").contains(type) && end.isAfter(score))
            end = score;
        // 恰在入科时可先手填评分，不能为凑出观察窗口读取未来资料。
        if (!start.isBefore(end) && !(initial && start.equals(end))) {
            throw new IllegalArgumentException("评估时间与患者在科时段没有交集");
        }
        return new EvaluationWindow(start, end, score, now);
    }

    static LocalDateTime monthBefore(LocalDateTime time, ZoneId zone) {
        return time.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).minusMonths(1)
            .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    static LocalDateTime parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        LocalDateTime result = TimeUtils.fromIso8601String(iso, "UTC");
        if (result == null) throw new IllegalArgumentException("评估或评分时间格式错误");
        return result;
    }

    public static String iso(LocalDateTime time) {
        return time == null ? "" : TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    public boolean contains(LocalDateTime time) {
        return time != null && !time.isBefore(start) && time.isBefore(end);
    }

    boolean fullDay() {
        return Duration.between(start, end).equals(Duration.ofHours(24));
    }
}
