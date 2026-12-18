package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.query.MedicationExecutionReader;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
public class MedicationExecutionSnapshotModule implements SnapshotModule {
    public MedicationExecutionSnapshotModule(MedicationExecutionReader reader) {
        this.reader = reader;
    }

    @Override
    public Kind kind() {
        return Kind.MEDICATION_EXECUTION;
    }

    @Override
    public String lastModifiedAt(PatientSnapshotPB snapshot) {
        return snapshot.getMedicationExecutionLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB snapshot) {
        return snapshot.getMedicationExecutionSaIso8601();
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt) {
        snapshot.setMedicationExecutionLmaIso8601(modifiedAt).clearMedicationReport();
    }

    @Override
    public boolean needsRefresh(Context context, PatientSnapshotPB snapshot) {
        String savedAtIso = snapshotAt(snapshot);
        LocalDateTime savedAt = TimeUtils.fromIso8601String(savedAtIso, "UTC");
        if (savedAt == null) return true;
        // 旧快照即使没有执行条目也须补算，旧版本重写时还可能丢失条目的小时入量。
        if (!savedAtIso.equals(snapshot.getMedicationExecutionHourlySaIso8601())
            || snapshot.getMedicationExecutionsList().stream()
                .anyMatch(entry -> !entry.hasHourlyIntake())) return true;
        String modifiedIso = lastModifiedAt(snapshot);
        if (!StrUtils.isBlank(modifiedIso)) {
            LocalDateTime modifiedAt = TimeUtils.fromIso8601String(modifiedIso, "UTC");
            if (modifiedAt == null || !modifiedAt.isBefore(savedAt)) return true;
        }
        LocalDateTime now = context.snapshotAt();
        if (!now.isAfter(savedAt) || now.isBefore(context.window().balanceStartUtc())) return false;
        LocalDateTime dayEnd = context.window().balanceEndUtc();
        if (savedAt.isBefore(dayEnd)) {
            if (!now.isBefore(dayEnd) || !savedAt.isAfter(context.window().balanceStartUtc())
                || snapshot.getMedicationExecutionsList().stream()
                    .anyMatch(entry -> isRunning(entry, savedAt))) return true;
            return reader.hasActualEventSince(context.pid(), savedAt, now);
        }
        List<Long> unfinished = snapshot.getMedicationExecutionsList().stream()
            .filter(entry -> entry.getEndTimeIso8601().isEmpty())
            .map(MedicationExecutionDayEntryPB::getExecutionId).toList();
        return reader.hasCompletedSince(unfinished, savedAt, now);
    }

    private boolean isRunning(MedicationExecutionDayEntryPB entry, LocalDateTime savedAt) {
        if ((entry.hasIsContinuous() && !entry.getIsContinuous())
            || !entry.getEndTimeIso8601().isEmpty()) return false;
        for (int i = entry.getActionCount() - 1; i >= 0; i--) {
            if (!entry.getAction(i).hasActionType()) continue;
            switch (entry.getAction(i).getActionType()) {
                case ACTION_TYPE_START, ACTION_TYPE_RESUME, ACTION_TYPE_ADJUST_SPEED:
                    return true;
                case ACTION_TYPE_PAUSE, ACTION_TYPE_COMPLETE:
                    return false;
                default:
                    break;
            }
        }
        // 窗口内只有快推或无动作时，延至上次快照时点的区间来自此前的运行状态。
        return entry.getRunningSpanCount() > 0 && savedAt.equals(TimeUtils.fromIso8601String(
            entry.getRunningSpan(entry.getRunningSpanCount() - 1).getEndTimeIso8601(), "UTC"));
    }

    @Override
    public boolean needsReportRefresh(Context context, PatientSnapshotPB snapshot) {
        // 护理单已保留预录和运行中动作，时间推进时无需重查执行表。
        return SnapshotModule.super.needsRefresh(context, snapshot)
            || !snapshot.hasMedicationReport()
            || !snapshot.getMedicationReport().getLoadedAtIso8601().equals(snapshotAt(snapshot));
    }

    @Override
    public void refresh(Context context, /* OUT */ PatientSnapshotPB.Builder snapshot) {
        MedicationExecutionReader.SnapshotData data = reader.getSnapshot(
            context.pid(), context.window(), context.snapshotAt());
        String refreshedAt = TimeUtils.toIso8601StringWithNanos(context.snapshotAt(), "UTC");
        snapshot.clearMedicationExecutions().addAllMedicationExecutions(data.records())
            .setMedicationReport(data.report())
            .setMedicationExecutionSaIso8601(refreshedAt)
            .setMedicationExecutionHourlySaIso8601(refreshedAt);
    }

    private final MedicationExecutionReader reader;
}
