package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreItemPB;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

/** ICU-18 仅认可可核对的完整量表。配置中的编码负责选源，不能替代评分内容。 */
record ConsciousnessScore(String scale, int points) {
    static ConsciousnessScore fromScore(PatientScore row) {
        if (row.getScore() == null || row.getScore().isBlank()) return null;
        ScoreGroupPB group = ProtoUtils.decodeScoreGroupPB(row.getScore());
        if (group == null || !group.getCode().equals(row.getScoreGroupCode())
            || !group.hasGroupScore()) return null;
        // 用落库选项核验总分。无法识别的历史版式不按今天科室的自定义配置重算。
        boolean gcs = group.getItemCount() == GCS.size();
        Map<String, List<String>> choices = gcs ? GCS : FOUR;
        if (group.getItemCount() != choices.size()) return null;
        Set<String> seen = new HashSet<>();
        int total = 0;
        for (ScoreItemPB item : group.getItemList()) {
            List<String> options = choices.get(item.getCode());
            if (options == null || !seen.add(item.getCode())
                || item.getScoreOptionCodeCount() != 1) return null;
            int index = options.indexOf(item.getScoreOptionCode(0));
            if (index < 0) return null;
            total += gcs ? index + 1 : index;
        }
        if (group.getGroupScore().getInt32Val() != total) return null;
        String display = row.getScoreStr();
        if (display == null || display.isBlank()) display = group.getGroupScoreText();
        if (!display.isBlank() && number(display) != total) return null;
        String code = row.getScoreGroupCode().toLowerCase(Locale.ROOT);
        if (gcs ? code.contains("four") : code.contains("gcs")) return null;
        return new ConsciousnessScore(gcs ? "GCS" : "FOUR", total);
    }

    static ConsciousnessScore fromObservation(String code, String text) {
        String name = code.toLowerCase(Locale.ROOT);
        boolean gcs = name.contains("gcs");
        if (gcs == name.contains("four")) return null;
        int number = number(text);
        if (gcs && number >= 3 && number <= 15) return new ConsciousnessScore("GCS", number);
        if (!gcs && number >= 0 && number <= 16) return new ConsciousnessScore("FOUR", number);
        return null;
    }

    private static int number(String text) {
        Matcher match = POINTS.matcher(text.strip());
        return match.matches() ? Integer.parseInt(match.group(1)) : -1;
    }

    private static final Pattern POINTS = Pattern.compile("(\\d{1,2})(?:\\.0+)?\\s*分?");
    // 内置选项按分值升序排列，GCS 每项始于 1，FOUR 每项始于 0。
    private static final Map<String, List<String>> GCS = Map.of(
        "eye_opening", List.of("closed", "open_to_pain", "open_to_voice", "normal"),
        "verbal_response", List.of("no_response", "incomprehensible_sounds",
            "inappropriate_words", "confused", "oriented"),
        "motor_response", List.of("no_response", "extension_to_pain", "flexion_to_pain",
            "withdrawal_from_pain", "localizes_pain", "obeys_commands"));
    private static final Map<String, List<String>> FOUR = Map.of(
        "eye_response", List.of("no_eye_response", "open_to_pain", "open_to_sound",
            "open_no_tracking", "track_or_blink"),
        "motor_response", List.of("no_motor_response", "extension_to_pain",
            "flexion_to_pain", "localizes_pain", "follows_commands"),
        "brainstem_reflex", List.of("no_brainstem_reflex", "loss_of_both_reflexes",
            "loss_of_one_reflex", "one_dilated_pupil", "intact"),
        "respiration", List.of("vent_depend_or_apnea", "over_breathing_vent",
            "irregular_breathing", "cheyne_stokes", "normal_breathing"));
}
