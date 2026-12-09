package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.util.List;
import java.util.Objects;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.NursingOrderCompletionPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.orders.nursing.NursingOrderReader;
import com.jingyicare.jingyi_icis_engine.service.orders.nursing.NursingOrderReader
    .CompletedExecution;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@RequiredArgsConstructor
public class NursingOrderCompletionSnapshotModule implements SnapshotModule {
    @Override
    public Kind kind() {
        return Kind.NURSING_ORDER_COMPLETION;
    }

    @Override
    public String lastModifiedAt(PatientSnapshotPB snapshot) {
        return snapshot.getNursingOrderCompletionLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB snapshot) {
        return snapshot.getNursingOrderCompletionSaIso8601();
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt) {
        snapshot.setNursingOrderCompletionLmaIso8601(modifiedAt);
    }

    @Override
    public void refresh(Context context, /* OUT */ PatientSnapshotPB.Builder snapshot) {
        List<NursingOrderCompletionPB> completions = reader.readCompleted(
                context.pid(), context.window().monitoringStartUtc(),
                context.window().monitoringEndUtc()).stream()
            .map(NursingOrderCompletionSnapshotModule::toNursingOrderCompletionPB)
            .toList();
        snapshot.clearNursingOrderCompletions().addAllNursingOrderCompletions(completions);
        snapshot.setNursingOrderCompletionSaIso8601(
            TimeUtils.toIso8601StringWithSeconds(context.snapshotAt(), "UTC"));
    }

    private static NursingOrderCompletionPB toNursingOrderCompletionPB(CompletedExecution entry) {
        return NursingOrderCompletionPB.newBuilder()
            .setExecutionId(entry.executionId())
            .setNursingOrderId(entry.nursingOrderId())
            .setNursingOrderName(Objects.toString(entry.orderName(), ""))
            .setPlanTimeIso8601(TimeUtils.toIso8601StringWithNanos(entry.planTimeUtc(), "UTC"))
            .setCompletedTimeIso8601(
                TimeUtils.toIso8601StringWithNanos(entry.completedTimeUtc(), "UTC"))
            .setCompletedBy(Objects.toString(entry.completedBy(), ""))
            .setNote(Objects.toString(entry.note(), ""))
            .build();
    }

    private final NursingOrderReader reader;
}
