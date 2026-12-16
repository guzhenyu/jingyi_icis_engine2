package com.jingyicare.jingyi_icis_engine.proto;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.junit.jupiter.api.Test;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;

import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientTubeRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class TubeSkincareProtoCompatibilityTests {
    @Test
    void sharedViewStillUsesOriginalPackageAndDefaultJsonFields() throws IOException {
        assertThat(PatientTubeRecordPB.getDescriptor().getFullName())
            .isEqualTo("com.jingyicare.jingyi_icis_engine.proto.PatientTubeRecordPB");
        GetPatientTubeRecordsResp data = ProtoUtils.parseJsonToProto("""
            {"record":[{"patientTubeRecordId":"9007199254740993","attributes":[
                {"tubeAttrId":7,"value":"18"}]}]}
            """, GetPatientTubeRecordsResp.newBuilder());
        assertThat(data.getRecord(0).getPatientTubeRecordId()).isEqualTo(9007199254740993L);
        String json = ProtoUtils.protoToJson(data);
        assertThat(json).contains("patientTubeRecordId", "attributes", "isRetainedOnDischarge");
        assertThat(ProtoUtils.<GetPatientTubeRecordsResp>parseJsonToProto(
            json, GetPatientTubeRecordsResp.newBuilder())).isEqualTo(data);
    }

    @Test
    void olderBinaryWriterPreservesAllSevenFieldsWhenUpdatingBga()
        throws IOException, DescriptorValidationException {
        Descriptor current = PatientSnapshotPB.getDescriptor();
        FileDescriptor file = current.getFile();
        FileDescriptorProto.Builder legacy = file.toProto().toBuilder();
        DescriptorProto.Builder message = legacy.getMessageTypeBuilder(current.getIndex());
        message.clearField();
        current.toProto().getFieldList().stream().filter(field -> field.getNumber() <= 31)
            .forEach(message::addField);
        Descriptor old = FileDescriptor.buildFrom(legacy.build(),
            file.getDependencies().toArray(FileDescriptor[]::new))
            .findMessageTypeByName("PatientSnapshotPB");
        assertThat(old.findFieldByNumber(31).getName()).isEqualTo("bga_record_sa_iso8601");
        PatientSnapshotPB now = ProtoUtils.parseJsonToProto("""
            {"pid":"12","bgaRecordSaIso8601":"before",
             "tubeRecords":[{"record":{"patientTubeRecordId":"32"},"isUnplannedRemoval":false}],
             "tubeRecordLmaIso8601":"a","tubeRecordSaIso8601":"b",
             "skincarePlans":[{"id":"35","attr":[{"id":"36","value":{}}]}],
             "skincareRecords":[{"id":"7","patientSkincarePlanId":"35"}],
             "skincareLmaIso8601":"c","skincareSaIso8601":"d"}
            """, PatientSnapshotPB.newBuilder());
        DynamicMessage oldRead = DynamicMessage.parseFrom(old, now.toByteArray());
        assertThat(oldRead.getUnknownFields().asMap().keySet())
            .containsExactly(32, 33, 34, 35, 36, 37, 38);
        DynamicMessage after = oldRead.toBuilder()
            .setField(old.findFieldByNumber(31), "after").build();
        PatientSnapshotPB restored = PatientSnapshotPB.parseFrom(after.toByteArray());
        assertThat(restored).isEqualTo(now.toBuilder().setBgaRecordSaIso8601("after").build());
        assertThat(restored.getTubeRecords(0).hasIsUnplannedRemoval()).isTrue();
        assertThat(restored.getSkincarePlans(0).getAttr(0).hasValue()).isTrue();
    }
}
