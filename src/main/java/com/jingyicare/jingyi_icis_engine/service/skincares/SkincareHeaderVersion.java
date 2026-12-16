package com.jingyicare.jingyi_icis_engine.service.skincares;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincarePlan;
import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincareRecord;

/** 只比较页面能整单覆盖的主表事实。单改属性也会更新修改人和时间，不据此拦截其他属性的编辑。 */
public final class SkincareHeaderVersion {
    private SkincareHeaderVersion() {}

    public static String of(PatientSkincarePlan plan) {
        return digest("plan", plan.getId(), plan.getPid(), plan.getDeptId(),
            plan.getSkincareTypeId(), plan.getCreatedAt(), plan.getCreatedBy(),
            plan.getAuditedAt(), plan.getAuditedBy());
    }

    public static String of(PatientSkincareRecord record) {
        return digest("record", record.getId(), record.getPid(), record.getDeptId(),
            record.getPatientSkincarePlanId(), record.getCreatedAt());
    }

    // 两端均使用数据库原始时刻，避免页面分钟格式丢失秒和微秒。长度前缀区分空值及字段边界。
    private static String digest(Object... fields) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            ByteBuffer length = ByteBuffer.allocate(Integer.BYTES);
            for (Object field : fields) {
                if (field == null) {
                    hash.update(length.putInt(0, -1).array());
                } else {
                    byte[] bytes = field.toString().getBytes(StandardCharsets.UTF_8);
                    hash.update(length.putInt(0, bytes.length).array());
                    hash.update(bytes);
                }
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法生成皮肤护理主表版本", e);
        }
    }
}
