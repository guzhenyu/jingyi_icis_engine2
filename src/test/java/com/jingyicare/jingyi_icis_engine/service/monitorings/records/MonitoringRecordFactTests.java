package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class MonitoringRecordFactTests {
    @Test
    void entityAndSnapshotGiveIdenticalDetailsAndTotalsWithoutRetainingTheEntity() {
        LocalDateTime time = LocalDateTime.of(2026, 1, 1, 0, 0, 15, 123456000);
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(1.25f)).build();
        PatientMonitoringRecord entity = PatientMonitoringRecord.builder().id(71L)
            .monitoringParamCode("water").effectiveTime(time).paramValueStr("1.250")
            .paramValue(ProtoUtils.encodeMonitoringValue(value)).unit("mL").source("").build();
        MonitoringRecordFact live = MonMapper.toMonitoringRecordFact(entity);
        entity.setParamValueStr("修改后的值");
        entity.setEffectiveTime(time.plusDays(1));
        MonitoringRecordFactPB snapshot = MonitoringRecordFactPB.newBuilder()
            .setRecordId(71).setParamCode("water").setRecordedValue(value)
            .setEffectiveTimeIso8601("2026-01-01T08:00:15.123456+08:00")
            .setRecordedValueText("1.250").setUnit("mL").setSource("").build();
        MonitoringRecordFact saved = MonMapper.toMonitoringRecordFact(snapshot);
        assertThat(saved).isEqualTo(live);
        assertThat(MonMapper.toMonitoringRecordFactPB(live)).isEqualTo(snapshot.toBuilder()
            .setEffectiveTimeIso8601("2026-01-01T00:00:15.123456Z").build());

        ValueMetaPB meta = ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT)
            .setUnit("mL").setDecimalPlaces(3).build();
        MonitoringParamPB water = MonitoringParamPB.newBuilder().setCode("water")
            .setValueMeta(meta).setBalanceType(MonEnums.BALANCE_TYPE_IN).build();
        MonitoringGroupBetaPB group = MonitoringGroupBetaPB.newBuilder().setId(1)
            .setBalanceRole(MonEnums.BALANCE_TYPE_IN).setSumValueMeta(meta).addParam(water).build();
        RecordTimeRange range = new RecordTimeRange(time, time.plusHours(1));
        BalanceStats fromDatabase = BalanceStatsCalculator.aggregate(
            BalanceCalculationInput.fromRecords(1, range, List.of(group), List.of(live)));
        BalanceStats fromSnapshot = BalanceStatsCalculator.aggregate(
            BalanceCalculationInput.fromRecords(1, range, List.of(group), List.of(saved)));
        BalanceRecordMapper mapper =
            new BalanceRecordMapper(Config.newBuilder().setZoneId("UTC").build());
        Map<String, MonitoringParamPB> params = Map.of("water", water);
        assertThat(mapper.toGroupRecords(fromDatabase, params)).isNotEmpty()
            .isEqualTo(mapper.toGroupRecords(fromSnapshot, params));
        assertThat(mapper.toSummaries(fromSnapshot, params))
            .isEqualTo(mapper.toSummaries(fromDatabase, params))
            .singleElement().satisfies(row -> assertThat(row.getSumMl()).isEqualTo(1.25));
    }

    @Test
    void incompleteSnapshotCannotTurnIntoAZeroOrEmptyReading() {
        MonitoringRecordFactPB row = MonitoringRecordFactPB.newBuilder()
            .setRecordId(71).setParamCode("water")
            .setEffectiveTimeIso8601("2026-01-01T00:00:00Z")
            .setRecordedValue(MonitoringValuePB.getDefaultInstance()).build();
        for (MonitoringRecordFactPB invalid : List.of(
            row.toBuilder().clearRecordId().build(),
            row.toBuilder().clearParamCode().build(),
            row.toBuilder().setEffectiveTimeIso8601("bad").build(),
            row.toBuilder().clearRecordedValue().build()
        )) {
            assertThatThrownBy(() -> MonMapper.toMonitoringRecordFact(invalid))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
