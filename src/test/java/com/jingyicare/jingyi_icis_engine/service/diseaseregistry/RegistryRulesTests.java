package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.IcisDoctorScoreViews.SofaScoreRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Admission;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Diagnosis;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryQuery.Request;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryResponse.Observation;

class RegistryRulesTests {
    @Test
    void localAdmissionDayRespectsDaylightSavingAndEmptyStates() {
        RegistryQuery q = request(null, List.of(), List.of("hr"), false)
            .validate("America/New_York");
        assertThat(Duration.between(q.start(), q.end()).toHours()).isEqualTo(23);
        assertThat(q.statuses()).containsExactlyInAnyOrder(1, 2, 3);
        assertThat(q.suspectKeywords()).isEmpty();
        assertThat(q.sofaRise()).isFalse();
        assertThat(q.lactate()).isFalse();
        assertThat(q.keywords()).containsExactly("脓毒症", "sepsis");
        assertThat(RegistryEnums.CODES).hasSize(10).contains("Spo2", "urine_output", "hr");
    }

    @Test
    void rejectsInvalidInputsRatherThanExpandingTheSearch() {
        for (Request invalid : List.of(
            request("0", List.of(), List.of(), true),
            request("2.1", List.of(), List.of(), true),
            request("8785", List.of(), List.of(), true),
            request("1", List.of(0), List.of(), true),
            request("1", List.of(), List.of("hidden"), true),
            new Request("D", "SEPSIS", "2026-01-01", "2026-03-01", List.of(), null,
                List.of("脓毒症"), true, List.of(), false, false, List.of(), List.of("age"), null)
        )) {
            assertThatThrownBy(() -> invalid.validate("UTC"))
                .isInstanceOf(RegistryQuery.Rejected.class);
        }
    }

    @Test
    void keywordAlternativesAndStructuredCodesRespectDifferentTimeSemantics() {
        RegistryQuery query = request("2", List.of(1), List.of(), true).validate("UTC");
        assertThat(RegistryDiagnosis.match(query, admission("ＳＥＰＳＩＳ"), WINDOW).direct())
            .isEqualTo("诊断文本");
        Diagnosis outside = new Diagnosis("SEPSIS", "脓毒症休克", T.plusHours(2));
        Diagnosis inside = new Diagnosis("SEPSIS", "配置名", T);
        assertThat(RegistryDiagnosis.match(query, admission("", outside), WINDOW)
            .eligible(query)).isFalse();
        RegistryDiagnosis both = RegistryDiagnosis.match(query,
            admission("肺炎", outside, inside, inside), WINDOW);
        assertThat(both.direct()).isEqualTo("结构化诊断");
        assertThat(both.text()).isEqualTo("肺炎；配置名");
        assertThat(both.suspectMatch()).isTrue();
        assertThat(RegistryDiagnosis.match(query, admission("腹腔感染"), WINDOW)
            .eligible(query)).isTrue();
    }

    @Test
    void onlyCompleteInWindowSofaContributesAndSameInstantCannotProveRise() {
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder();
        day.getDoctorScoreBuilder()
            .addSofa(score(1, -1, 16)).addSofa(score(2, 1, 0)).addSofa(score(3, 1, 7))
            .addSofa(score(4, 120, 12)).addSofa(score(5, 30, 18).setPid(3))
            .addSofa(score(6, 60, 14).clearAssessment());
        RegistrySofa first = RegistrySofa.collect(1, WINDOW, List.of(day.build()), warnings);
        assertThat(first.first().value()).isZero();
        assertThat(first.peak().value()).isEqualTo(7);
        assertThat(first.rose()).isFalse();
        day.getDoctorScoreBuilder().addSofa(score(7, 45, 2));
        assertThat(RegistrySofa.collect(1, WINDOW, List.of(day.build()), warnings).rose()).isTrue();
        day.getDoctorScoreBuilder().addSofa(score(8, 90, 8)).addSofa(score(9, 80, 8));
        RegistrySofa last = RegistrySofa.collect(1, WINDOW, List.of(day.build()), warnings);
        assertThat(last.peak().id()).isEqualTo(9);
    }

    @Test
    void observationsPreserveZeroAndPrecisionButNeverConvertWrongValuesToZero() {
        MonitoringParamPB.Builder param = MonitoringParamPB.newBuilder().setCode("hr");
        param.getValueMetaBuilder().setValueType(TypeEnumPB.FLOAT).setUnit("bpm");
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder();
        MonitoringRecordFactPB.Builder invalid = heart(5, 5, 89);
        invalid.getRecordedValueBuilder().setValue(GenericValuePB.newBuilder().setStrVal("x"));
        day.getObservationBuilder().addRecord(heart(1, 0, 88)).addRecord(heart(2, 0, 0))
            .addRecord(heart(3, 1, 77.5f)).addRecord(heart(4, 2, 30).setUnit("kPa"))
            .addRecord(invalid).addRecord(heart(6, 6, Float.NaN))
            .addRecord(heart(7, 7, 92).setParamCode("Spo2"))
            .addRecord(heart(8, 8, 88).setEffectiveTimeIso8601(WINDOW.end() + "Z"));
        List<Observation> rows = RegistryObservations.collect(WINDOW,
            List.of(day.build(), day.build()), Map.of("hr", param.build()), warnings);
        assertThat(rows).extracting(Observation::values).containsExactly(Map.of("hr", "0"),
            Map.of("hr", "77.5"), Map.of(), Map.of(), Map.of());
        assertThat(rows.get(1).time()).endsWith(".000001");
        assertThat(warnings).hasSize(2);
    }

    @Test
    void lactateRequiresApprovedUnvoidedMappedNumericResultWithClearUnit() {
        assertThat(hit(report("a", 1, "2.0"))).isTrue();
        assertThat(hit(report("b", 2, "1.99"))).isFalse();
        assertThat(hit(report("b", 2, "2").setStatus("撤销"))).isFalse();
        assertThat(hit(report("c", 3, "2").setHisPid("unrelated"))).isFalse();
        assertThat(hit(report("d", 4, "3").clearAuthTimeIso8601())).isFalse();
        assertThat(hit(report("e", 5, "3").setAuthTimeIso8601(T.plusDays(2) + "Z"))).isFalse();
        assertThat(hit(report("f", 6, "2").setCollectTimeIso8601(T.plusHours(2) + "Z")))
            .isFalse();
        PatientLisItemPB.Builder changed = report("r", 8, "2.5");
        changed.getResultsBuilder(0).setExternalParamCode("other");
        assertThat(hit(changed)).isFalse();
        changed.getResultsBuilder(0).setExternalParamCode("LAC").setUnit("mg/dL");
        assertThat(hit(changed)).isFalse();
        assertThat(hit(report("g", 7, "<2"))).isFalse();
        assertThat(warnings).hasSize(2);
    }

    @Test
    void avoidsNonBloodSamplesEvenWithTheSameLabCode() {
        assertThat(hit(report("a", 1, "2.0").setSampleName("动脉血"))).isTrue();
        assertThat(hit(report("a", 2, "8.0").setSampleName("脑脊液"))).isFalse();
        assertThat(warnings).hasSize(1);
    }

    @Test
    void retractedOrCorrectedHighLactateMustNotReappearFromCollectionSupplement() {
        PatientLisItemPB.Builder earlier = report("r", 10, "4.2");
        PatientLisItemPB.Builder newer = report("r", 11, "1.9");
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().addLisItems(newer)
            .addLisCollectionSupplements(earlier).build();
        assertThat(lactate.matches("his", WINDOW, List.of(day), warnings)).isFalse();
        newer.setAuthTimeIso8601(T.plusMinutes(30) + "Z");
        assertThat(hit(newer, earlier)).isTrue();
        // 采集在范围内，批准可以晚于筛选上界，但不能晚于查询时刻。
        newer.setAuthTimeIso8601(T.plusHours(5) + "Z");
        assertThat(hit(earlier, newer)).isFalse();
        assertThat(hit(earlier, report("independent", 12, "1"))).isTrue();
    }

    private Request request(String hours, List<Integer> statuses, List<String> codes,
                            boolean suspect) {
        return new Request("D", "SEPSIS", "2026-03-08", "2026-03-08", statuses,
            hours == null ? null : new BigDecimal(hours), List.of("脓毒症", " Sepsis ", "SEPSIS"),
            suspect, List.of("肺炎", "感染"), true, true, codes, List.of("diagnosis"), null);
    }

    private static Admission admission(String text, Diagnosis... diagnoses) {
        return new Admission(1, "", "", null, "", "his", T, null, text, List.of(diagnoses));
    }

    private SofaScoreRecordPB.Builder score(int id, int minutes, int points) {
        SofaScoreRecordPB.Builder score = SofaScoreRecordPB.newBuilder().setPid(1).setId(id)
            .setScoredAtIso8601(T.plusMinutes(minutes) + "Z");
        score.getAssessmentBuilder().setComplete(true);
        score.getScoreBuilder().setSofaScore(points);
        return score;
    }

    private MonitoringRecordFactPB.Builder heart(int id, int micros, float number) {
        MonitoringRecordFactPB.Builder row = MonitoringRecordFactPB.newBuilder().setRecordId(id)
            .setEffectiveTimeIso8601(T.plusNanos(micros * 1000L) + "Z").setParamCode("hr");
        row.getRecordedValueBuilder().getValueBuilder().setFloatVal(number);
        return row;
    }

    private PatientLisItemPB.Builder report(String report, int id, String number) {
        return PatientLisItemPB.newBuilder().setReportId(report).setHisPid("his")
            .setCollectTimeIso8601(T + "Z").setAuthTimeIso8601(T.plusHours(1) + "Z")
            .addResults(PatientLisResultPB.newBuilder().setId(id).setReportId(report)
                .setUnit("mmol/L").setExternalParamCode("LAC").setResultStr(number));
    }

    private boolean hit(PatientLisItemPB.Builder... reports) {
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder();
        for (PatientLisItemPB.Builder report : reports) day.addLisItems(report);
        return lactate.matches("his", WINDOW, List.of(day.build()), warnings);
    }

    private static final LocalDateTime T = LocalDateTime.of(2026, 3, 8, 8, 30);
    private static final RegistryWindow WINDOW =
        RegistryWindow.of(admission(""), 2, T.plusDays(1), "UTC");
    private final Set<String> warnings = new HashSet<>();
    private final RegistryLactate lactate =
        new RegistryLactate(List.of("LAC"), Set.of("撤销"));
}
