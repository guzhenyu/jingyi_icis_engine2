package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingExecutionRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateNursingExeRecordReq;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderRepository;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@RequiredArgsConstructor
class NursingExecutionCommand {
    StatusCode update(UpdateNursingExeRecordReq req, String actor) {
        return locks.forExecution(req.getId(), () -> {
            NursingExecutionRecord record = recordRepo.findById(req.getId()).orElse(null);
            if (record == null || Boolean.TRUE.equals(record.getIsDeleted())
                || orderRepo.findByIdAndIsDeletedFalse(record.getNursingOrderId()).isEmpty()) {
                return StatusCode.NURSING_EXE_RECORD_NOT_EXISTS;
            }

            boolean revoke = StrUtils.isBlank(req.getCompletedTimeIso8601());
            LocalDateTime completedTime = revoke ? null :
                TimeUtils.fromIso8601String(req.getCompletedTimeIso8601(), "UTC");
            if (!revoke && completedTime == null) return StatusCode.INVALID_TIME_FORMAT;

            record.setCompletedTime(completedTime);
            record.setCompletedBy(revoke ? "" : actor);
            record.setNote(revoke ? "" : req.getNote());
            record.setModifiedBy(actor);
            record.setModifiedAt(TimeUtils.getNowUtc());
            recordRepo.save(record);
            return StatusCode.OK;
        }, StatusCode.NURSING_EXE_RECORD_NOT_EXISTS);
    }

    StatusCode delete(long executionId, String actor) {
        return locks.forExecution(executionId, () -> {
            NursingExecutionRecord record = recordRepo.findById(executionId).orElse(null);
            if (record == null) return StatusCode.OK;

            record.setIsDeleted(true);
            record.setDeletedBy(actor);
            record.setDeletedAt(TimeUtils.getNowUtc());
            recordRepo.save(record);
            return StatusCode.OK;
        }, StatusCode.OK);
    }

    private final NursingOrderLocks locks;
    private final NursingExecutionRecordRepository recordRepo;
    private final NursingOrderRepository orderRepo;
}
