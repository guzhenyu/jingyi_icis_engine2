package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class BgaSnapshotProtocolTests {
    @Test
    void distinguishesLegacySnapshotFromRefreshedEmptyDayWithoutChangingOtherModules() {
        PatientSnapshotPB legacy = ProtoUtils.decodePatientSnapshot(LEGACY_PAYLOAD);
        assertThat(legacy.getObservation().getRecord(0).getRecordedValueText()).isEqualTo("72");
        assertThat(legacy.getLisItems(0).getResults(0).getResultStr()).isEqualTo("7.40");
        assertThat(legacy.getLisItemSaIso8601()).isEqualTo("2026-12-16T00:02:30Z");
        assertThat(legacy.getBgaRecordsList()).isEmpty();
        assertThat(legacy.getBgaRecordLmaIso8601()).isEmpty();
        assertThat(legacy.getBgaRecordSaIso8601()).isEmpty();

        PatientSnapshotPB empty = legacy.toBuilder().setBgaRecordSaIso8601(SNAPSHOT_AT).build();
        PatientSnapshotPB restored = ProtoUtils.decodePatientSnapshot(
            ProtoUtils.encodePatientSnapshot(empty));
        assertThat(restored.getBgaRecordsList()).isEmpty();
        assertThat(restored.getBgaRecordSaIso8601()).isEqualTo(SNAPSHOT_AT);
        assertThat(ProtoUtils.encodePatientSnapshot(
            restored.toBuilder().clearBgaRecordSaIso8601().build())).isEqualTo(LEGACY_PAYLOAD);
    }

    @Test
    void reusesBloodGasMessagesAndPreservesMinuteOriginalTextAndExplicitZero() {
        assertThat(PatientSnapshotPB.BGA_RECORDS_FIELD_NUMBER).isEqualTo(29);
        assertThat(PatientSnapshotPB.BGA_RECORD_LMA_ISO8601_FIELD_NUMBER).isEqualTo(30);
        assertThat(PatientSnapshotPB.BGA_RECORD_SA_ISO8601_FIELD_NUMBER).isEqualTo(31);

        PatientBgaRecordPB record = PatientBgaRecordPB.newBuilder()
            .setId(45).setPid(11).setBgaCategoryId(1)
            .setEffectiveTimeIso8601("2026-12-16T00:02Z")
            .setRecordedBy("录入人").setReviewedBy("审核人")
            .addBgaResult(BgaResultPB.newBuilder().setId(46).setParamCode("BE")
                .setValue(GenericValuePB.newBuilder().setFloatVal(0f)).setValueStr("0.00"))
            .addBgaResult(BgaResultPB.newBuilder().setId(47).setParamCode("PH"))
            .build();
        PatientSnapshotPB snapshot = ProtoUtils.decodePatientSnapshot(LEGACY_PAYLOAD).toBuilder()
            .addBgaRecords(record).setBgaRecordLmaIso8601("2026-12-16T00:02:37Z")
            .setBgaRecordSaIso8601(SNAPSHOT_AT).build();

        PatientSnapshotPB restored = ProtoUtils.decodePatientSnapshot(
            ProtoUtils.encodePatientSnapshot(snapshot));
        assertThat(restored).isEqualTo(snapshot);
        PatientBgaRecordPB saved = restored.getBgaRecords(0);
        assertThat(saved.getBgaResult(0).hasValue()).isTrue();
        assertThat(saved.getBgaResult(0).getValue().getFloatVal()).isZero();
        assertThat(saved.getBgaResult(0).getValueStr()).isEqualTo("0.00");
        assertThat(saved.getBgaResult(1).hasValue()).isFalse();
    }

    // 用 a76cae2 的 PatientSnapshotPB 编码，包含观察记录和 LIS，末字段为 28。
    private static final String LEGACY_PAYLOAD =
        "CAsSCjIwMjYtMTItMTaaAQwKCggHEgJIUioCNzLSAQ8KAlIxkgEICBUyBDcuNDDa"
        + "ARQyMDI2LTEyLTE2VDAwOjAxOjU4WuIBFDIwMjYtMTItMTZUMDA6MDI6MzBa";
    private static final String SNAPSHOT_AT = "2026-12-16T00:02:40Z";
}
