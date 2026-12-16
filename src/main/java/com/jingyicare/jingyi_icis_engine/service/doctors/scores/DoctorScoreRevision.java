package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;

/** 版本绑定评分主键、患者、量表类型和已保存的评估内容。 */
final class DoctorScoreRevision {
    private DoctorScoreRevision() {}

    static String of(DoctorScore row) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // 键、时刻和 base64 串均不含换行符。字典或展示格式变更不改变所见版本。
            String[] parts = {
                row.getType(), row.getId().toString(), row.getPid().toString(),
                String.valueOf(row.getScoreTime()), String.valueOf(row.getEvalStartAt()),
                String.valueOf(row.getEvalEndAt()), String.valueOf(row.getModifiedAt()),
                row.getAssessmentPb()
            };
            for (String part : parts) {
                digest.update(part.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法生成评分版本", ex);
        }
    }
}
