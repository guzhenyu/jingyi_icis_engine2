package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.*;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class DoctorScoreStorageTests extends DoctorScoreDatabaseFixture {
    @Test
    void concurrentCreatesSharePatientLockAndUpdateCannotCollide() throws Exception {
        CyclicBarrier gate = new CyclicBarrier(2);
        Callable<Integer> submit = simultaneously(gate,
            () -> saveSofa(null, start(0)).getFirst().getCode());
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> first = pool.submit(submit);
            Future<Integer> second = pool.submit(submit);
            assertThat(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(0, StatusCode.SOFA_SCORE_ALREADY_EXISTS_VALUE);
        }
        Long other = saveSofa(null, start(1)).getSecond();
        assertThat(saveSofa(other, start(0)).getFirst().getCode())
            .isEqualTo(StatusCode.SOFA_SCORE_ALREADY_EXISTS_VALUE);
        assertThat(count("doctor_scores")).isEqualTo(2);
        assertThat(reader.list("Sofa", pid, start(0), start(1), 0).getSofaCount()).isEqualTo(2);
        assertThat(reader.list("Sofa", pid, start(0), start(1), 1).getSofa(0).getId())
            .isEqualTo(other);
    }

    @Test
    void concurrentEditsDeleteAndDayReadsAgreeOnOneRevision() throws Exception {
        List<LocalDate> dates = List.of(DAY.minusDays(1), DAY, DAY.plusDays(1));
        LocalDateTime boundary = start(0);
        // 默认覆盖两个竞争场景。长时验证可用 -Djingyi.test.doctors.raceRounds=N 重复。
        int rounds = Integer.getInteger("jingyi.test.doctors.raceRounds", 2);
        try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < rounds; ++i) {
                boolean allowDelete = i % 2 == 1;
                Long id = saveSofa(null, boundary.minusSeconds(1)).getSecond();
                assertThat(id).isNotNull();
                List<DoctorScoreEntry> before = snapshotScores(dates, false);
                String version = before.getFirst().getSofa(0).getVersion();
                assertThat(version).isNotBlank();

                CyclicBarrier gate = new CyclicBarrier(3);
                Future<ReturnCode> left = pool.submit(simultaneously(gate,
                    () -> move(id, boundary, version)));
                Future<ReturnCode> right = pool.submit(simultaneously(gate,
                    () -> allowDelete ? writer.delete("Sofa", id, version)
                        : move(id, boundary.plusDays(1), version)));
                Future<List<DoctorScoreEntry>> reading = pool.submit(simultaneously(gate,
                    () -> snapshotScores(dates, false)));
                ReturnCode first = left.get(20, TimeUnit.SECONDS);
                ReturnCode second = right.get(20, TimeUnit.SECONDS);
                assertThat(List.of(first.getCode(), second.getCode())).containsExactlyInAnyOrder(
                    0, StatusCode.INVALID_PARAM_VALUE_VALUE);
                assertThat((first.getCode() == 0 ? second : first).getMsg()).contains("刷新");

                // 快照请求可以排在首个提交之前或之后，但整批必须反映同一个版本。
                List<DoctorScoreEntry> after = snapshotScores(dates, false);
                assertThat(reading.get(20, TimeUnit.SECONDS)).isIn(before, after);
                assertThat(after).isEqualTo(snapshotScores(dates, true));
                DoctorScoreEntry current = reader.list("Sofa", pid, null, null, 0);
                assertThat(current.getSofaCount())
                    .isEqualTo(allowDelete && second.getCode() == 0 ? 0 : 1);
                for (int day = 0; day < dates.size(); day++) {
                    DoctorScoreEntry expected = day == (first.getCode() == 0 ? 1 : 2)
                        ? current : DoctorScoreEntry.getDefaultInstance();
                    assertThat(after.get(day)).isEqualTo(expected);
                }
                assertThat(writer.delete("Sofa", id, version).getMsg()).contains("刷新");
                if (current.getSofaCount() == 1) {
                    assertThat(writer.delete("Sofa", id, current.getSofa(0).getVersion())
                        .getCode()).isZero();
                }
                assertThat(snapshotScores(dates, false))
                    .containsOnly(DoctorScoreEntry.getDefaultInstance());
            }
        }
    }

    private List<DoctorScoreEntry> snapshotScores(List<LocalDate> dates, boolean force) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result = snapshots.get(pid, dates, force);
        assertThat(result.getFirst().getCode()).isZero();
        assertThat(result.getSecond()).hasSize(dates.size());
        return result.getSecond().stream().map(PatientSnapshotPB::getDoctorScore).toList();
    }

    private static <T> Callable<T> simultaneously(CyclicBarrier gate, Callable<T> operation) {
        return () -> {
            login();
            try {
                gate.await(10, TimeUnit.SECONDS);
                return operation.call();
            } finally {
                SecurityContextHolder.clearContext();
            }
        };
    }

    @Test
    void newCapriniRequiresMenuAndKeepsEventsAndServerSideConfirmation() {
        String code = "Caprini2013";
        VTECapriniScorePB draft = VTECapriniScorePB.newBuilder()
            .addThreePointsRiskFactor(DoctorScoreFactorPB.newBuilder().setCode("dvt_pe_history")
                .setValue(GenericValuePB.newBuilder().setBoolVal(true)))
            .addEvent(CapriniEventPB.newBuilder().setEventKey("event-1")
                .addFactorCode("dvt_pe_history")).setTotalScore(3).build();
        List<String> confirmed = missing(code, draft);
        String time = iso(start(0));
        assertThat(writer.save("Caprini", pid, null, time, "", "", draft, confirmed, "")
            .getFirst().getCode()).isNotZero();
        assertThat(writer.save(code, pid, null, time, "", "", draft, confirmed, "")
            .getFirst().getCode()).isNotZero();
        assertThat(menus.addDeptDoctorScoreTypes(ProtoUtils.protoToJson(
            AddDeptDoctorScoreTypesReq.newBuilder().setDeptId(DEPT)
                .addScoreTypeCode("Padua").addScoreTypeCode(code).addScoreTypeCode(code)
                .build())).getRt().getCode()).isZero();
        assertThat(menus.reorderDeptDoctorScoreTypes(ProtoUtils.protoToJson(
            ReorderDeptDoctorScoreTypesReq.newBuilder().setDeptId(DEPT)
                .addScoreTypeCode(code).build())).getRt().getCode()).isZero();
        assertThat(typeRepo.findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(DEPT))
            .extracting(row -> row.getCode()).containsExactly(code, "Padua");
        Pair<ReturnCode, Long> saved = writer.save(
            code, pid, null, time, "", "", draft, confirmed, "");
        assertThat(saved.getFirst().getCode()).isZero();
        assertThat(menus.deleteDeptDoctorScoreType(ProtoUtils.protoToJson(
            DeleteDeptDoctorScoreTypeReq.newBuilder().setDeptId(DEPT).setScoreTypeCode(code)
                .build())).getRt().getCode()).isZero();
        DoctorScoreEntry entry = reader.list(code, pid, null, null, 0);
        assertThat(entry.getVteCaprini2013(0).getScore()).isEqualTo(draft);
        DoctorScoreAssessmentPB summary = entry.getVteCaprini2013(0).getAssessment();
        assertThat(summary.hasVteCaprini()).isFalse();
        assertThat(summary.getConfirmedBy()).isEqualTo(entry.getVteCaprini2013(0).getScoredBy());
        assertThat(summary.getConfirmedAtIso8601()).isNotBlank();
        assertThat(summary.getComplete()).isFalse();
        assertThat(entry.getVteCapriniCount()).isZero();
        assertThat(days(1, false, DAY).getFirst().getDoctorScore()).isEqualTo(entry);
    }

    @Test
    void lateEntryRequiresScoreInstantDuringStayAndPreservesBothEndpoints() {
        LocalDateTime admitted = start(-3);
        LocalDateTime discharged = start(1).plusSeconds(47).plusNanos(123456000);
        jdbc.update("UPDATE patient_records SET discharge_time = ? WHERE id = ?", discharged, pid);
        Long first = saveSofa(null, admitted).getSecond();
        assertThat(first).isNotNull();
        DoctorScore initial = scores.findById(first).orElseThrow();
        assertThat(initial.getEvalStartAt()).isEqualTo(admitted);
        assertThat(initial.getEvalEndAt()).isEqualTo(admitted);
        String exact = TimeUtils.toIso8601StringWithNanos(discharged, "UTC");
        assertThat(writer.save("Sofa", pid, null, exact, "", "",
            SOFAScorePB.getDefaultInstance(), sofaMissing(), "").getFirst().getCode()).isZero();
        String beyond = TimeUtils.toIso8601StringWithNanos(discharged.plusNanos(1000), "UTC");
        assertThat(writer.save("Sofa", null, first, beyond, iso(start(-1)), iso(start(0)),
            SOFAScorePB.getDefaultInstance(), sofaMissing(), sofaVersion(first))
            .getFirst().getMsg()).contains("出科");
        assertThat(count("doctor_scores")).isEqualTo(2);
        assertThat(scores.findById(first).orElseThrow().getScoreTime()).isEqualTo(admitted);
    }

    @Test
    void resolvesDefaultAndClipsSelectedWindowOnlyWhenSaving() {
        Long id = saveSofa(null, start(0)).getSecond();
        DoctorScore record = scores.findById(id).orElseThrow();
        assertThat(record.getEvalStartAt()).isEqualTo(start(0).minusHours(24));
        assertThat(record.getEvalEndAt()).isEqualTo(start(0));
        jdbc.update("UPDATE patient_records SET discharge_time = ? WHERE id = ?", start(1), pid);
        assertThat(writer.save("Sofa", null, id, iso(start(0)), iso(start(-4)), iso(start(2)),
            SOFAScorePB.getDefaultInstance(), sofaMissing(), sofaVersion(id))
            .getFirst().getCode()).isZero();
        record = scores.findById(id).orElseThrow();
        assertThat(record.getEvalStartAt()).isEqualTo(start(-3));
        assertThat(record.getEvalEndAt()).isEqualTo(start(1));
        assertThat(writer.save("Sofa", null, id, iso(start(0)), iso(start(-5)), iso(start(-4)),
            SOFAScorePB.getDefaultInstance(), sofaMissing(), sofaVersion(id)).getFirst().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
        jdbc.update("UPDATE patient_records SET admission_time = NULL WHERE id = ?", pid);
        assertThat(saveSofa(id, start(0)).getFirst().getMsg()).contains("入科时间");
        assertThat(reader.list("Sofa", pid, null, null, 0).getSofaCount()).isOne();
        assertThat(writer.delete("Sofa", id, sofaVersion(id)).getCode()).isZero();
    }
}
