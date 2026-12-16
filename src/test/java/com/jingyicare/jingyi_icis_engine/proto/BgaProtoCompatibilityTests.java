package com.jingyicare.jingyi_icis_engine.proto;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaSyncSourceResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReviewPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveBgaSyncSourceReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaSyncSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class BgaProtoCompatibilityTests {
    @Test
    void distinguishesUnsetDefaultLisAndExplicitFalseThroughJson() throws IOException {
        GetBgaSyncSourceResp missing = GetBgaSyncSourceResp.getDefaultInstance();
        assertThat(missing.hasSource()).isFalse();
        assertThat(missing.getSource().hasFromLis()).isFalse();
        GetBgaSyncSourceResp inferred = missing.toBuilder()
            .setSource(BgaSyncSourcePB.newBuilder().setFromLis(true)).build();
        GetBgaSyncSourceResp decoded = ProtoUtils.parseJsonToProto(
            ProtoUtils.protoToJson(inferred), GetBgaSyncSourceResp.newBuilder());
        assertThat(decoded.getConfigured()).isFalse();
        assertThat(decoded.getSource().getFromLis()).isTrue();

        SaveBgaSyncSourceReq request = ProtoUtils.parseJsonToProto("""
            {"deptId":"A","source":{"fromLis":false,"categoryId":2}}
            """, SaveBgaSyncSourceReq.newBuilder());
        GetBgaSyncSourceResp saved = GetBgaSyncSourceResp.newBuilder()
            .setConfigured(true).setSource(request.getSource()).build();
        String json = ProtoUtils.protoToJson(saved);
        assertThat(json).contains("\"fromLis\"");
        GetBgaSyncSourceResp restored = ProtoUtils.parseJsonToProto(
            json, GetBgaSyncSourceResp.newBuilder());
        assertThat(restored.getConfigured()).isTrue();
        assertThat(restored.getSource().hasFromLis()).isTrue();
        assertThat(restored.getSource().getFromLis()).isFalse();
        assertThat(restored.getSource().getCategoryId()).isEqualTo(2);
    }

    @Test
    void keepsDisplayNamesAndOnlyCarriesWarningsAndVersionsInWebMessages() throws IOException {
        long id = 9007199254740993L;
        PatientBgaRecordPB record = PatientBgaRecordPB.newBuilder()
            .setId(id).setRecordedBy("录入人").setModifiedBy("修改人").setReviewedBy("审核人").build();
        GetPatientBgaRecordsResp old = GetPatientBgaRecordsResp.newBuilder()
            .addRecord(record).build();
        assertThat(ProtoUtils.protoToJson(old)).contains("录入人", "修改人", "审核人")
            .doesNotContain("syncWarning", "reviewVersion", "fromMonitoring");

        String json = ProtoUtils.protoToJson(old.toBuilder().addSyncWarning("保留冲突分钟")
            .putReviewVersion(id, "v1").build());
        assertThat(json).contains("\"9007199254740993\"", "\"reviewVersion\"", "\"syncWarning\"");
        GetPatientBgaRecordsResp restored = ProtoUtils.parseJsonToProto(
            json, GetPatientBgaRecordsResp.newBuilder());
        assertThat(restored.getRecord(0)).isEqualTo(record);
        assertThat(restored.getReviewVersionMap()).containsEntry(id, "v1");
        assertThat(restored.getSyncWarningList()).containsExactly("保留冲突分钟");

        ReviewPatientBgaRecordsReq review = ProtoUtils.parseJsonToProto("""
            {"id":["9007199254740993"],"reviewTimeIso8601":"2026-12-16T08:00:00Z",
             "expectedVersion":{"9007199254740993":"v1"}}
            """, ReviewPatientBgaRecordsReq.newBuilder());
        assertThat(review.getIdList()).containsExactly(id);
        assertThat(review.getExpectedVersionMap()).isEqualTo(restored.getReviewVersionMap());
    }
}
