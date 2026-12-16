package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.time.LocalDateTime;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;

/** 血气主明细共用的审计规则。首次录入、最近修改和独立审核分别记录。 */
public final class BgaRecordAudit {
    private BgaRecordAudit() {}

    public static void record(PatientBgaRecord row, CurrentAccount account, LocalDateTime at) {
        row.setRecordedBy(account.autoAcctId());
        row.setRecordedByAccountName(account.acctName());
        row.setRecordedAt(at);
    }

    // 仅在新增、手改或来源及结果确有更正时调用。补录和审核不更改修改人。
    public static void modify(PatientBgaRecord row, CurrentAccount account, LocalDateTime at) {
        row.setModifiedBy(account.autoAcctId());
        row.setModifiedByAccountName(account.acctName());
        row.setModifiedAt(at);
        row.setReviewedBy(null);
        row.setReviewedByAccountName(null);
        row.setReviewedAt(null);
    }

    static void review(PatientBgaRecord row, CurrentAccount account, LocalDateTime at) {
        row.setReviewedBy(account.autoAcctId());
        row.setReviewedByAccountName(account.acctName());
        row.setReviewedAt(at);
    }

    public static void delete(PatientBgaRecord row, CurrentAccount account, LocalDateTime at) {
        row.setIsDeleted(true);
        row.setDeletedBy(account.autoAcctId());
        row.setDeletedByAccountName(account.acctName());
        row.setDeletedAt(at);
    }

    public static void delete(
        PatientBgaRecordDetail detail, CurrentAccount account, LocalDateTime at
    ) {
        detail.setIsDeleted(true);
        detail.setDeletedBy(account.autoAcctId());
        detail.setDeletedAt(at);
    }
}
