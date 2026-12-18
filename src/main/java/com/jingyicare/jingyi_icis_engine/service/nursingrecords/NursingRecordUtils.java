package com.jingyicare.jingyi_icis_engine.service.nursingrecords;

import java.time.LocalDateTime;
import java.util.Objects;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.nursingrecords.NursingRecord;
import com.jingyicare.jingyi_icis_engine.repository.nursingrecords.NursingRecordRepository;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Component
public class NursingRecordUtils {
    public NursingRecordUtils(NursingRecordRepository recordRepo) {
        this.recordRepo = recordRepo;
    }

    // 调用方在同一个业务事务内锁定旧记录。
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean updateNursingRecord(
        NursingRecord old, String content, LocalDateTime effectiveTimeUtc, String modifiedBy,
        String modifiedByAccountName, LocalDateTime nowUtc, boolean enableUpdatingCreatedBy
    ) {
        if (Objects.equals(old.getContent(), content)
            && Objects.equals(old.getEffectiveTime(), effectiveTimeUtc)) return false;

        NursingRecord replacement = old.toBuilder()
            .id(null)
            .content(content)
            .effectiveTime(effectiveTimeUtc == null ? old.getEffectiveTime() : effectiveTimeUtc)
            .isDeleted(false)
            .deletedBy(null)
            .deletedAt(null)
            .reviewedBy(null)
            .reviewedByAccountName(null)
            .reviewedAt(null)
            .modifiedBy(modifiedBy)
            .modifiedByAccountName(modifiedByAccountName)
            .modifiedAt(nowUtc)
            .createdBy(enableUpdatingCreatedBy ? modifiedBy : old.getCreatedBy())
            .createdByAccountName(enableUpdatingCreatedBy
                ? modifiedByAccountName : old.getCreatedByAccountName())
            .createdAt(enableUpdatingCreatedBy ? nowUtc : old.getCreatedAt())
            .build();

        // 先让旧行退出活动记录的部分唯一索引，两次写入一起提交。
        old.setIsDeleted(true);
        old.setDeletedBy(modifiedBy);
        old.setDeletedAt(nowUtc);
        recordRepo.saveAndFlush(old);
        recordRepo.save(replacement);
        if (StrUtils.isBlank(old.getContent())) recordRepo.delete(old);
        return true;
    }

    private final NursingRecordRepository recordRepo;
}
