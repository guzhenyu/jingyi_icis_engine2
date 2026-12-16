package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;

import com.google.protobuf.UnknownFieldSet;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class DoctorScoreSnapshotTests extends DoctorScoreDatabaseFixture {
    @Test
    void batchesStaleDaysAndInvalidatesBothSidesOfMonitoringBoundary() {
        LocalDate previous = DAY.minusDays(1);
        LocalDate next = DAY.plusDays(1);
        List<PatientSnapshotPB> empty = days(1, false, previous, DAY, next);
        assertThat(empty).allSatisfy(value -> {
            assertThat(value.getDoctorScoreSaIso8601()).isNotBlank();
            assertThat(value.getDoctorScore()).isEqualTo(DoctorScoreEntry.getDefaultInstance());
        });
        PatientSnapshotPB legacy = empty.getFirst().toBuilder().clearDoctorScore()
            .clearDoctorScoreSaIso8601()
            .setUnknownFields(UnknownFieldSet.newBuilder().mergeVarintField(999, 7).build())
            .build();
        jdbc.update("""
            UPDATE patient_snapshots SET payload = ? WHERE pid = ? AND statistics_date = ?
            """,
            ProtoUtils.encodePatientSnapshot(legacy), pid, previous);
        assertThat(days(1, false, previous, DAY, next).getFirst().getUnknownFields())
            .isEqualTo(legacy.getUnknownFields());
        days(0, false, previous, DAY, next);
        LocalDateTime now = TimeUtils.getNowUtc().withNano(0);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(now);
            Long id = saveSofa(null, start(0).minusMinutes(1)).getSecond();
            assertThat(id).isNotNull();
            assertThat(days(1, false, previous, DAY).getFirst().getDoctorScore().getSofaCount())
                .isOne();
            assertThat(saveSofa(id, start(0)).getFirst().getCode()).isZero();
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(2));
            List<PatientSnapshotPB> moved = days(1, false, previous, DAY, next);
            assertThat(moved.getFirst().getDoctorScore().getSofaCount()).isZero();
            assertThat(moved.get(1).getDoctorScore().getSofa(0).getId()).isEqualTo(id);
            assertThat(moved.getLast().getDoctorScoreLmaIso8601()).isBlank();
            days(0, false, previous, DAY, next);
            assertThat(writer.delete("Sofa", id, sofaVersion(id)).getCode()).isZero();
            assertThat(days(1, false, DAY).getFirst().getDoctorScore().getSofaCount()).isZero();
            assertThat(saveSofa(null, start(0)).getFirst().getCode()).isZero();
        }
    }

    @Test
    void aSlowerWriterClockStillInvalidatesBothDaysAndTheLastDeletion() {
        LocalDateTime now = TimeUtils.getNowUtc().withNano(0);
        LocalDate previous = DAY.minusDays(1);
        Long id = saveSofa(null, start(0).minusSeconds(1)).getSecond();
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(5));
            List<PatientSnapshotPB> before = days(1, false, previous, DAY);
            String version = before.getFirst().getDoctorScore().getSofa(0).getVersion();
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(3));
            assertThat(move(id, start(0), version).getCode()).isZero();

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(6));
            List<PatientSnapshotPB> moved = days(1, false, previous, DAY);
            assertThat(moved.getFirst().getDoctorScore().getSofaCount()).isZero();
            assertThat(moved.getLast().getDoctorScore().getSofa(0).getId()).isEqualTo(id);
            days(0, false, previous, DAY);

            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(4));
            String latest = moved.getLast().getDoctorScore().getSofa(0).getVersion();
            assertThat(writer.delete("Sofa", id, latest).getCode()).isZero();
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(7));
            assertThat(days(1, false, DAY).getFirst().getDoctorScore().getSofaCount()).isZero();
            days(0, false, DAY);
        }
    }

    @Test
    void invalidationFailureRollsBackScoreAndSnapshotTogether() {
        SnapshotService failing = mock(SnapshotService.class);
        doAnswer(call -> {
            snapshots.markModified(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            throw new IllegalStateException("模拟失效失败");
        }).when(failing).markModified(any(), any(), any());
        DoctorScoreWriter local = new DoctorScoreWriter(config, jdbc, locks, patients, users,
            scores, typeRepo, failing, calculator);
        assertThatThrownBy(() -> local.save("Sofa", pid, null, iso(start(0)), "", "",
            SOFAScorePB.getDefaultInstance(), sofaMissing(), "")).hasMessageContaining("模拟失效失败");
        assertThat(count("doctor_scores")).isZero();
        assertThat(count("patient_snapshots")).isZero();
    }

    @Autowired private LockExecutor locks;
    @Autowired private PatientReader patients;
    @Autowired private UserQuery users;
}
