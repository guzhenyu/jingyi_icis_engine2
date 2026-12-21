package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicalOrderIdsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository.Execution;
import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository.HisOrder;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class NutritionTrialCalcTests {
    @Test
    void orderAndStartMayReferToDifferentOrdersThroughTheExact48HourBoundary() {
        QcPatientFacts patient = patient(1, new Stay(ADMIT, null));
        order(patient, "second", ADMIT.plusHours(8), EN);
        order(patient, "first", ADMIT, EN);
        medication(patient, "second", LIMIT, "NG", ACTION_TYPE_START);

        QcSeries series = calculate(List.of(patient), config(), CUTOFF);
        IcuQcNutritionTrialPB value = series.total().value().getNutrition();
        assertThat(value.getEligibleStayCount()).isEqualTo(1);
        assertThat(value.getOrdered().getRatio()).isEqualTo(1);
        assertThat(value.getStarted().getRatio()).isEqualTo(1);
        assertThat(series.month(ADMIT).value().getNutrition()).isEqualTo(value);
        assertThat(series.month(LIMIT).value().getNutrition().getStarted().getState())
            .isEqualTo(IcuQcTrialRateStatePB.ICU_QC_TRIAL_RATE_EMPTY);
        IcuQcNutritionStayPB row = series.total().nutritionStays().getFirst();
        assertThat(row.getFirstOrderId()).isEqualTo("first");
        assertThat(row.getStartOrderId()).isEqualTo("second");
        assertThat(row.getRouteCode()).isEqualTo("NG");
        assertThat(row.getStartedInWindow()).isTrue();
        assertThat(row.getStartSource())
            .isEqualTo(IcuQcNutritionStartSourcePB.ICU_QC_EN_SOURCE_MEDICATION);
    }

    @Test
    void lateStartProducesAnExplicitZeroAndExact48HourDischargeDoesNotQualify() {
        QcPatientFacts late = patient(1, new Stay(ADMIT, ADMIT.plusHours(72)));
        order(late, "a", ADMIT.plusHours(12), EN);
        medication(late, "a", ADMIT.plusHours(50), "NG", ACTION_TYPE_START);
        QcPatientFacts shortStay = patient(2, new Stay(ADMIT, LIMIT));

        QcSeries series = calculate(List.of(late, shortStay), config(), CUTOFF);
        IcuQcNutritionTrialPB value = series.total().value().getNutrition();
        assertThat(value.getEligibleStayCount()).isEqualTo(1);
        assertThat(value.getOrdered().getNumerator()).isEqualTo(1);
        assertThat(value.getStarted().hasRatio()).isTrue();
        assertThat(value.getStarted().getRatio()).isZero();
        assertThat(series.total().nutritionStays()).singleElement().satisfies(row -> {
            assertThat(row.hasStartedInWindow()).isTrue();
            assertThat(row.getStartedInWindow()).isFalse();
        });
    }

    @Test
    void usesSeparateAdmissionMonthsAndObservesAnOngoingStayAtTheCutoff() {
        LocalDateTime back = ADMIT.plusDays(5);
        QcPatientFacts patient = patient(1, new Stay(ADMIT, ADMIT.plusHours(60)),
            new Stay(back, null));
        order(patient, "gap", ADMIT.plusDays(4), EN);
        order(patient, "back", back, EN);
        QcSeries observing = calculate(List.of(patient), config(), back.plusHours(48));
        assertThat(observing.total().value().getNutrition().getObservingCount()).isEqualTo(1);
        assertThat(observing.total().value().getNutrition().getEligibleStayCount()).isEqualTo(1);
        assertThat(observing.total().nutritionStays().getLast().hasOrderedInWindow()).isFalse();

        QcSeries full = calculate(List.of(patient), config(), CUTOFF);
        assertThat(full.total().value().getNutrition().getEligibleStayCount()).isEqualTo(2);
        assertThat(full.month(ADMIT).value().getNutrition().getOrdered().getRatio()).isZero();
        assertThat(full.month(back).value().getNutrition().getOrdered().getRatio()).isEqualTo(1);
    }

    @Test
    void requiresANamedLinkedNursingCompletionAndIgnoresThePlanTime() {
        QcPatientFacts patient = patient(1, new Stay(ADMIT, null));
        order(patient, "n", ADMIT.plusHours(6), EN);
        patient.nursingOrderIds().put(1L, "n");
        patient.completions().add(completed("开始鼻饲后护理", ADMIT.plusHours(8)));
        patient.completions().add(completed("开始鼻饲", LIMIT.plusNanos(1000)));
        QcSeries series = calculate(List.of(patient), config(), CUTOFF);
        IcuQcNutritionStayPB row = series.total().nutritionStays().getFirst();
        assertThat(row.getStartSource())
            .isEqualTo(IcuQcNutritionStartSourcePB.ICU_QC_EN_SOURCE_NURSING);
        assertThat(row.hasStartedInWindow()).isTrue();
        assertThat(row.getStartedInWindow()).isFalse();
        assertThat(row.getStartOrderId()).isEqualTo("n");
        patient.nursingOrderIds().clear();
        row = calculate(List.of(patient), config(), CUTOFF).total().nutritionStays().getFirst();
        assertThat(row.hasStartedInWindow()).isFalse();
    }

    @Test
    void unknownRouteMissingActionsAndReplacedIngredientsNeverMasqueradeAsStarts() {
        QcPatientFacts route = patient(1, new Stay(ADMIT, null));
        QcPatientFacts plan = patient(2, new Stay(ADMIT, null));
        QcPatientFacts replaced = patient(3, new Stay(ADMIT, null));
        List<QcPatientFacts> patients = List.of(route, plan, replaced);
        patients.forEach(p -> order(p, "a", ADMIT, EN));
        medication(route, "a", LIMIT, "IV", ACTION_TYPE_START);
        medication(plan, "a", LIMIT, "NG", ACTION_TYPE_COMPLETE);
        medication(replaced, "a", LIMIT, "NG", ACTION_TYPE_START);
        MedicationExecutionDayEntryPB.Builder dose = replaced.doses().get(1L).toBuilder();
        dose.getEffectiveDosageGroupBuilder().getMdBuilder(0).setCode("other");
        replaced.doses().put(1L, dose.build());

        QcSeries series = calculate(patients, config(), CUTOFF);
        IcuQcNutritionTrialPB value = series.total().value().getNutrition();
        assertThat(value.getOrdered().getRatio()).isEqualTo(1);
        assertThat(value.getPendingStartCount()).isEqualTo(3);
        assertThat(value.getReviewStayCount()).isEqualTo(3);
        assertThat(value.getStarted().getState())
            .isEqualTo(IcuQcTrialRateStatePB.ICU_QC_TRIAL_RATE_INCOMPLETE);
        assertThat(value.getStarted().hasRatio()).isFalse();
        assertThat(series.total().nutritionStays())
            .allSatisfy(row -> assertThat(row.hasStartedInWindow()).isFalse());
    }

    @Test
    void orderExclusionsAndUnconfiguredExecutionsPreserveTheIndependentOrderRate() {
        QcPatientFacts patient = patient(1, new Stay(ADMIT, null));
        order(patient, "a", ADMIT, "肠内营养冲管");
        order(patient, "b", ADMIT, "肠内营养护理");
        order(patient, "c", ADMIT, "肠内营养试验");
        order(patient, "late", LIMIT.plusNanos(1000), EN);
        IcuQcConfigPB.Builder config = config().toBuilder();
        config.getEnteralNutritionWithin48HRateBuilder()
            .clearNursingStartOrderName().clearEnteralAdministrationRouteCode();

        QcSeries series = calculate(List.of(patient), config.build(), CUTOFF);
        IcuQcNutritionTrialPB value = series.total().value().getNutrition();
        assertThat(value.getOrdered().hasRatio()).isTrue();
        assertThat(value.getOrdered().getRatio()).isZero();
        assertThat(value.getStarted().getState())
            .isEqualTo(IcuQcTrialRateStatePB.ICU_QC_TRIAL_RATE_UNCONFIGURED);
        assertThat(value.getPendingStartCount()).isEqualTo(1);
    }

    @Test
    void transferWithOngoingFeedingAndMissingHisPatientIdAreNotAssumedNegative() {
        QcPatientFacts fed = patient(1, new Stay(ADMIT, null));
        MedicationExecutionDayEntryPB.Builder dose = MedicationExecutionDayEntryPB.newBuilder()
            .setStartTimeIso8601(ADMIT.minusDays(1) + "Z").setIsContinuous(true);
        dose.getEffectiveDosageGroupBuilder().addMdBuilder().setName(EN);
        fed.doses().put(1L, dose.build());
        QcPatientFacts missing = patient(2, new Stay(ADMIT, null));
        missing.patient().setHisPatientId("");
        QcSeries series = calculate(List.of(fed, missing), config(), CUTOFF);
        IcuQcNutritionTrialPB value = series.total().value().getNutrition();
        assertThat(value.getOrdered().hasRatio()).isFalse();
        assertThat(value.getPendingStartCount()).isEqualTo(2);
        assertThat(value.getStarted().hasRatio()).isFalse();
    }

    private static QcSeries calculate(
        List<QcPatientFacts> patients, IcuQcConfigPB config, LocalDateTime asOf
    ) {
        QcSeries series = new QcSeries(ADMIT, ADMIT.plusMonths(1),
            "UTC", QcSeries.Mode.MONTH_DETAILS);
        NutritionTrialCalc.calculate(patients, config, asOf, Map.of(QcMetric.NUTRITION, series));
        return series;
    }

    private static IcuQcConfigPB config() {
        IcuQcConfigPB.Builder config = IcuQcConfigPB.newBuilder();
        config.getEnteralNutritionWithin48HRateBuilder().addEnteralNutritionOrderKeyword("肠内营养")
            .addExcludedOrderKeyword("试验").addEnteralAdministrationRouteCode("NG")
            .addNursingStartOrderName("开始鼻饲");
        return config.build();
    }

    private static QcPatientFacts patient(long id, Stay... stays) {
        PatientRecord patient = new PatientRecord();
        patient.setId(id);
        patient.setHisPatientId("H" + id);
        patient.setAdmissionTime(ADMIT);
        patient.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_ADMITTED);
        return new QcPatientFacts(patient, List.of(stays));
    }

    private static void order(QcPatientFacts patient, String id, LocalDateTime at, String name) {
        HisOrder order = mock(HisOrder.class);
        when(order.getOrderTime()).thenReturn(at);
        when(order.getOrderId()).thenReturn(id);
        when(order.getOrderName()).thenReturn(name);
        when(order.getOrderCode()).thenReturn("1");
        patient.orders().put(id, order);
    }

    private static void medication(
        QcPatientFacts patient, String id, LocalDateTime at, String route, int actionType
    ) {
        Execution row = mock(Execution.class);
        when(row.getExecutionId()).thenReturn(1L);
        when(row.getGroupId()).thenReturn(2L);
        when(row.getStartTime()).thenReturn(at);
        when(row.getMedicalOrderIds()).thenReturn(
            ProtoUtils.encodeOrderIds(MedicalOrderIdsPB.newBuilder().addId(id).build()));
        patient.executions().add(row);
        MedicationExecutionDayEntryPB.Builder dose = MedicationExecutionDayEntryPB.newBuilder()
            .setExecutionId(1).setOrderGroupId(2).setAdministrationRouteCode(route);
        dose.getEffectiveDosageGroupBuilder().addMdBuilder().setName(EN).setCode("1");
        patient.doses().put(1L, dose.build());
        patient.actions().put(1L, List.of(MedicationExecutionDayActionPB.newBuilder()
            .setActionType(actionType).setActionTimeIso8601(at + "Z").build()));
    }

    private static NursingOrderCompletionPB completed(String name, LocalDateTime at) {
        return NursingOrderCompletionPB.newBuilder().setNursingOrderId(1).setExecutionId(2)
            .setNursingOrderName(name).setPlanTimeIso8601(ADMIT.plusHours(2) + "Z")
            .setCompletedTimeIso8601(at + "Z").build();
    }

    private static final String EN = "肠内营养液";
    private static final LocalDateTime ADMIT = LocalDateTime.of(2025, 1, 31, 1, 0);
    private static final LocalDateTime LIMIT = ADMIT.plusHours(48);
    private static final LocalDateTime CUTOFF = ADMIT.plusDays(12);
}
