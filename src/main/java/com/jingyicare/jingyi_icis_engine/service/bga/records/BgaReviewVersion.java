package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 审核绑定主记录和全部活动明细的落库值，独立于页面格式、字典及上游当前值。 */
public final class BgaReviewVersion {
    private BgaReviewVersion() {
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法生成血气审核版本", e);
        }
    }

    public static String of(PatientBgaRecord row, List<PatientBgaRecordDetail> details) {
        BgaReviewVersion version = new BgaReviewVersion();
        version.append(
            "bga-v1", row.getId(), row.getPid(), row.getDeptId(),
            row.getBgaCategoryId(), row.getBgaCategoryName(), row.getEffectiveTime(),
            row.getRawRecordId(), row.getLisItemCode(), row.getFromMonitoring(),
            row.getRecordedBy(), row.getRecordedByAccountName(), row.getRecordedAt(),
            row.getModifiedBy(), row.getModifiedByAccountName(), row.getModifiedAt(),
            row.getReviewedBy(), row.getReviewedByAccountName(), row.getReviewedAt(),
            row.getIsDeleted(), row.getDeletedBy(), row.getDeletedByAccountName(),
            row.getDeletedAt()
        );
        List<PatientBgaRecordDetail> active = orderedActive(details);
        version.append(active.size());
        for (PatientBgaRecordDetail detail : active) {
            version.append(
                detail.getId(), detail.getRecordId(), detail.getMonitoringParamCode(),
                detail.getParamValue(), detail.getParamValueStr(),
                detail.getModifiedBy(), detail.getModifiedAt(),
                detail.getIsDeleted(), detail.getDeletedBy(), detail.getDeletedAt()
            );
        }
        return HexFormat.of().formatHex(version.digest.digest());
    }

    // BgaReader 已对活动明细按 ID 排序。其他调用方传入乱序或已删行时也不改变原列表。
    private static List<PatientBgaRecordDetail> orderedActive(List<PatientBgaRecordDetail> rows) {
        long previous = Long.MIN_VALUE;
        for (PatientBgaRecordDetail row : rows) {
            if (Boolean.TRUE.equals(row.getIsDeleted()) || row.getId() < previous) {
                return rows.stream().filter(d -> !Boolean.TRUE.equals(d.getIsDeleted()))
                    .sorted(Comparator.comparing(PatientBgaRecordDetail::getId)).toList();
            }
            previous = row.getId();
        }
        return rows;
    }

    // 逐字段写入 UTF-8 字节长度，-1 表示 NULL，0 表示空串（可能是有效的数值零）。
    private void append(Object... fields) {
        for (Object field : fields) {
            if (field == null) {
                digest.update(length.putInt(0, -1).array());
                continue;
            }
            // 同一事务刚写入的时间可能仍带纳秒，需要与 PostgreSQL 回读值一致。
            String value = field instanceof LocalDateTime time
                ? TimeUtils.roundToMicros(time).toString() : field.toString();
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            digest.update(length.putInt(0, bytes.length).array());
            digest.update(bytes);
        }
    }

    private final MessageDigest digest;
    private final ByteBuffer length = ByteBuffer.allocate(Integer.BYTES);
}
