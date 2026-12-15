package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.utils.Consts;

class MedicationIntakeProjectionTests {
    @Test
    void mergesBeforeConvertingToTheConfiguredTypeAndFormatting() {
        List<MedicationIntakeProjection.Hour> hours = List.of(
            hour("iv", START, 0.3), hour("iv", START, 0.4),
            hour("tube", START, 0.75), hour("tube", START, 0.75),
            hour("iv", START.plusHours(1), 0.0042), hour("iv", START.plusHours(1), 0.0042));
        List<MonitoringRecordFact> facts = MedicationIntakeProjection.project(RANGE, PARAMS, hours);

        assertThat(facts).allSatisfy(fact -> {
            assertThat(fact.recordId()).isEqualTo(Consts.VIRTUAL_RECORD_ID);
            assertThat(fact.source()).isEqualTo("medication");
            assertThat(fact.unit()).isEqualTo("ml");
        });
        assertThat(facts).extracting(MonitoringRecordFact::paramCode,
            MonitoringRecordFact::effectiveTime, MonitoringRecordFact::valueText,
            fact -> fact.value().getValue().getFloatVal(),
            fact -> fact.value().getValue().getInt32Val())
            .containsExactlyInAnyOrder(
                tuple("iv", START, "0.70", 0.7f, 0),
                tuple("tube", START, "1", 0f, 1),
                tuple("iv", START.plusHours(1), "0.01", 0.0084f, 0));
    }

    @Test
    void sortsByExecutionIdBeforeTruncatingAnIntegerVolume() {
        List<MedicationIntakeProjection.Hour> hours = List.of(
            new MedicationIntakeProjection.Hour(16L, "iv", "tube", START, 0.7,
                MedicationIntakeProjection.Source.ACTIONS),
            new MedicationIntakeProjection.Hour(14L, "iv", "tube", START, 0.2,
                MedicationIntakeProjection.Source.STORED_STAT),
            new MedicationIntakeProjection.Hour(15L, "iv", "tube", START, 0.1,
                MedicationIntakeProjection.Source.ACTIONS));
        List<MonitoringRecordFact> facts = MedicationIntakeProjection.project(RANGE, PARAMS, hours);
        assertThat(facts).singleElement().satisfies(fact ->
            assertThat(fact.value().getValue().getInt32Val()).isOne());
        assertThat(MedicationIntakeProjection.project(RANGE, PARAMS, hours.reversed()))
            .isEqualTo(facts);
    }

    @Test
    void clipsToHalfOpenRangeAndKeepsExplicitZeroOnlyForMappedCodes() {
        List<MedicationIntakeProjection.Hour> hours = List.of(
            hour(null, START, 1), hour("unknown", START, 2),
            hour("iv", START.minusHours(1), 3), hour("tube", RANGE.endExclusiveUtc(), 4),
            hour("iv", START, 0));
        List<MonitoringRecordFact> facts = MedicationIntakeProjection.project(RANGE, PARAMS, hours);
        assertThat(facts).singleElement().satisfies(fact -> {
            assertThat(fact.paramCode()).isEqualTo("iv");
            assertThat(fact.effectiveTime()).isEqualTo(START);
            assertThat(fact.value().hasValue()).isTrue();
            assertThat(fact.value().getValue().getFloatVal()).isZero();
            assertThat(fact.valueText()).isEqualTo("0.00");
        });
        assertThat(MedicationIntakeProjection.project(RANGE, PARAMS, List.of())).isEmpty();
    }

    private static MedicationIntakeProjection.Hour hour(
        String code, LocalDateTime time, double ml
    ) {
        return new MedicationIntakeProjection.Hour(
            1L, "route", code, time, ml, MedicationIntakeProjection.Source.ACTIONS);
    }

    private static MonitoringParamPB param(String code, TypeEnumPB type) {
        return MonitoringParamPB.newBuilder().setCode(code)
            .setValueMeta(ValueMetaPB.newBuilder().setValueType(type).setDecimalPlaces(2)
                .setPadZeroDecimal(true).setUnit("ml")).build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 15, 8, 0);
    private static final RecordTimeRange RANGE = new RecordTimeRange(START, START.plusHours(2));
    private static final Map<String, MonitoringParamPB> PARAMS = Map.of(
        "iv", param("iv", TypeEnumPB.FLOAT), "tube", param("tube", TypeEnumPB.INT32));
}
