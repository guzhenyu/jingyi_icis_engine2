package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MedicationFactorsTests {
    @Test
    void unmappedSolidCannotDoubleTheDoseAttributedToOneVasopressor() {
        MedicationDosagePB second = NE.toBuilder().setCode("OTHER").build();
        for (boolean adjustable : List.of(false, true)) {
            FactorSession result = evaluate(row(61, rate(6, 0.133, adjustable), NE, second));
            assertThat(result.added).isEmpty();
            assertThat(result.evidence).singleElement().satisfies(item -> {
                assertThat(item.getSelected()).isFalse();
                assertThat(item.getSourceId()).isEqualTo("61");
                assertThat(item.getExternalCode()).isEqualTo("NE");
                assertThat(item.getUnit()).isEqualTo("mL/h");
                assertThat(item.getReason()).contains("整组药速");
            });
        }
    }

    @Test
    void onlyOneSolidWithOptionalLiquidCanBeUsed() {
        MedicationRateCalculationPB rate = rate(3, 0.067, false);
        MedicationDosagePB solution = MedicationDosagePB.newBuilder()
            .setCode("NS").setDose(50).setDoseUnit("mL").build();
        for (MedicationExecutionDayEntryPB entry : List.of(
            row(62, rate, NE), row(63, rate, NE, solution),
            row(64, rate, NE, MedicationDosagePB.newBuilder().setCode("NS")
                .setIntakeVolMl(50).build()),
            row(65, rate, NE.toBuilder().setDose(0.003).setDoseUnit("g").build(), solution))) {
            FactorSession result = evaluate(entry);
            assertThat(result.added.get(KEY).getValue().getFloatVal()).isEqualTo(0.067f);
        }
    }

    @Test
    void groupAndRateMustAgreeEvenWhenTheActionItselfIsMathematicallyConsistent() {
        MedicationRateCalculationPB valid = rate(3, 0.067, false);
        MedicationDosagePB liquid = MedicationDosagePB.newBuilder().setCode("X")
            .setFormType(DosageFormTypeEnum.DFT_LIQUID).setIntakeVolMl(50).build();
        for (MedicationExecutionDayEntryPB entry : List.of(
            row(66, rate(3, 0.067, true), NE),
            row(67, rate(6, 0.133, false), NE),
            row(68, valid, NE, liquid.toBuilder().setSolidMg(3).build()),
            row(69, valid, NE, liquid.toBuilder().setShouldCalculateRate(true).build()),
            row(70, valid, NE, MedicationDosagePB.newBuilder().setCode("X").build()),
            row(78, valid, NE, liquid.toBuilder().setDose(1).setDoseUnit("片")
                .setSpec("6mg*999999999999片").build()),
            row(71, valid, NE.toBuilder().setSolidMg(2).build()),
            row(72, valid, NE, NE.toBuilder().setCode("NE2").build()))) {
            assertThat(evaluate(entry).added).isEmpty();
        }
    }

    @Test
    void unusableMixedGroupDoesNotDiscardAnotherConfirmedExecution() {
        MedicationDosagePB second = NE.toBuilder().setCode("OTHER").build();
        FactorSession result = evaluate(row(73, rate(6, 0.133, false), NE, second),
            row(74, rate(3, 0.067, false), NE));
        assertThat(result.added.get(KEY).getValue().getFloatVal()).isEqualTo(0.067f);
        assertThat(result.evidence).filteredOn(item -> item.getSelected())
            .singleElement().matches(item -> item.getSourceId().equals("74"));
    }

    @Test
    void priorDayActionsMustMatchTheCurrentMedication() {
        MedicationExecutionDayEntryPB entry = row(75, rate(3, 0.067, false), NE);
        MedicationExecutionDayEntryPB prior = entry.toBuilder().clearRunningSpan()
            .setEffectiveDosageGroup(MedicationDosageGroupPB.newBuilder()
                .addMd(NE.toBuilder().setCode("OTHER")))
            .setAction(0, entry.getAction(0).toBuilder()
                .setActionTimeIso8601(iso(START.minusHours(1)))).build();
        when(reader.earlierActions(eq(1L), eq("U"), eq(START.minusHours(1)), eq(START), any()))
            .thenReturn(List.of(PatientSnapshotPB.newBuilder().addMedicationExecutions(prior)
                .build()));
        FactorSession result = evaluate(entry.toBuilder().clearAction()
            .setStartTimeIso8601(iso(START.minusHours(1))).build());
        assertThat(result.added).isEmpty();
        assertThat(result.evidence).singleElement()
            .matches(item -> item.getReason().contains("整组药速"));
    }

    @Test
    void interruptedOrUnverifiableSecondHalfCannotExtendTheFirstHalf() {
        MedicationExecutionDayEntryPB entry = row(76, rate(3, 0.067, false), NE);
        MedicationExecutionDayActionPB.Builder next = entry.getAction(0).toBuilder()
            .setActionTimeIso8601(iso(START.plusMinutes(30))).setActionId(2);
        MedicationExecutionDayEntryPB stopped = entry.toBuilder().addAction(
            next.setActionType(ACTION_TYPE_COMPLETE)).build();
        MedicationExecutionDayEntryPB adjusted = entry.toBuilder().addAction(
            next.setActionType(ACTION_TYPE_ADJUST_SPEED)
                .setRateCalculation(rate(3, 0.067, true))).build();
        assertThat(evaluate(stopped).added).isEmpty();
        assertThat(evaluate(adjusted).added).isEmpty();
    }

    @Test
    void dobutamineUseDoesNotRequireAttributionOfTheMixturesDose() {
        MedicationDosagePB drug = NE.toBuilder().setCode("DB").build();
        MedicationExecutionDayEntryPB entry = row(77, rate(6, 0.133, true), drug,
            NE.toBuilder().setCode("OTHER").build());
        FactorSession result = evaluate(entry);
        assertThat(result.added.get(MedicationFactors.DOBUTAMINE).getValue().getBoolVal()).isTrue();
    }

    private FactorSession evaluate(MedicationExecutionDayEntryPB... entries) {
        Map<String, Set<String>> mappings = Map.of(KEY, Set.of("NE", "NE2"),
            MedicationFactors.DOBUTAMINE, Set.of("DB"));
        EvaluationWindow window = new EvaluationWindow(START, END, END, END);
        FactorSession session = new FactorSession("Sofa", window, mappings.keySet(), Map.of(),
            DoctorScorePB.getDefaultInstance());
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addAllMedicationExecutions(List.of(entries)).build();
        MedicationFactors.collect(session, 1L, "U", reader, List.of(day), mappings);
        return session;
    }

    private MedicationRateCalculationPB rate(double mg, double dose, boolean adjustable) {
        return MedicationRateCalculationPB.newBuilder().setWeightKg(60)
            .setSolidAmount(mg).setSolidUnit("mg").setSolidChangable(adjustable)
            .setTotalMl(50).setAdministrationRate(4).setDoseRateAmount(dose)
            .setDoseRateUnit("μg/kg/min").build();
    }

    private MedicationExecutionDayEntryPB row(long id, MedicationRateCalculationPB rate,
        MedicationDosagePB... drugs) {
        return MedicationExecutionDayEntryPB.newBuilder().setExecutionId(id)
            .setStartTimeIso8601(iso(START)).setEffectiveDosageGroup(
                MedicationDosageGroupPB.newBuilder().addAllMd(List.of(drugs)))
            .addRunningSpan(MedicationRunningSpanPB.newBuilder().setAdministrationRateMlH(4)
                .setStartTimeIso8601(iso(START)).setEndTimeIso8601(iso(START.plusHours(1))))
            .addAction(MedicationExecutionDayActionPB.newBuilder().setActionType(ACTION_TYPE_START)
                .setActionTimeIso8601(iso(START)).setAdministrationRateMlH(4)
                .setActionId(1).setRateCalculation(rate)).build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2025, 4, 4, 0, 0);
    private static final LocalDateTime END = START.plusDays(1);
    private static final String KEY = MedicationFactors.NOREPINEPHRINE;
    private static final MedicationDosagePB NE = MedicationDosagePB.newBuilder()
        .setCode("NE").setDose(3).setDoseUnit("mg").build();
    private final DoctorSnapshotReader reader = mock();
}
