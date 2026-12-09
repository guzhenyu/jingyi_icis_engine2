package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;
import java.util.Objects;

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

            // 使用数据库实际保存的微秒精度判断归属，避免切点进位时只失效旧日。
            if (completedTime != null) completedTime = TimeUtils.roundToMicros(completedTime);
            LocalDateTime previousTime = record.getCompletedTime();
            String completedBy = revoke ? "" : actor;
            String note = revoke ? "" : req.getNote();
            boolean changed = !Objects.equals(previousTime, completedTime)
                || !Objects.equals(completedBy, record.getCompletedBy())
                || !Objects.equals(note, record.getNote());
            LocalDateTime nowUtc = TimeUtils.getNowUtc();

            record.setCompletedTime(completedTime);
            record.setCompletedBy(completedBy);
            record.setNote(note);
            record.setModifiedBy(actor);
            record.setModifiedAt(nowUtc);
            recordRepo.save(record);
            if (changed) {
                completionChanges.markExecutionChanged(
                    record.getPid(), previousTime, completedTime, nowUtc);
            }
            return StatusCode.OK;
        }, StatusCode.NURSING_EXE_RECORD_NOT_EXISTS);
    }

    StatusCode delete(long executionId, String actor) {
        return locks.forExecution(executionId, () -> {
            NursingExecutionRecord record = recordRepo.findById(executionId).orElse(null);
            if (record == null) return StatusCode.OK;

            boolean visibleCompletion = !Boolean.TRUE.equals(record.getIsDeleted())
                && record.getCompletedTime() != null
                && orderRepo.findByIdAndIsDeletedFalse(record.getNursingOrderId()).isPresent();
            LocalDateTime nowUtc = TimeUtils.getNowUtc();
            record.setIsDeleted(true);
            record.setDeletedBy(actor);
            record.setDeletedAt(nowUtc);
            recordRepo.save(record);
            if (visibleCompletion) {
                completionChanges.markExecutionChanged(
                    record.getPid(), record.getCompletedTime(), null, nowUtc);
            }
            return StatusCode.OK;
        }, StatusCode.OK);
    }

    private final NursingOrderLocks locks;
    private final NursingExecutionRecordRepository recordRepo;
    private final NursingOrderRepository orderRepo;
    private final NursingOrderCompletionChanges completionChanges;
}
