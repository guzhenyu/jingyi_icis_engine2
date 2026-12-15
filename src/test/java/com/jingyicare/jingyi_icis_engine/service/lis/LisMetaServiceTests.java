package com.jingyicare.jingyi_icis_engine.service.lis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.jingyicare.jingyi_icis_engine.entity.lis.ExternalLisParam;
import com.jingyicare.jingyi_icis_engine.entity.lis.LisParam;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateExternalLisParamReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.ExternalLisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisParamWithTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.lis.ExternalLisParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.lis.LisParamRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class LisMetaServiceTests extends TestsBase {
    @AfterEach
    void clearData() {
        params.deleteAllByIdInBatch(List.of("meta-1", "meta-2"));
        external.deleteById("meta-ext");
    }

    @Test
    void initializeAppendsOnlyMissingDefaultsAndPreservesConfiguredMappings() {
        params.save(LisParam.builder().paramCode("meta-1").paramName("已配置")
            .displayOrder(5).externalParamCode(" OLD , OLD, ,X ").build());
        int previousMax = params.findAll().stream().mapToInt(LisParam::getDisplayOrder)
            .max().orElseThrow();
        LisConfigPB.Builder defaults = LisConfigPB.newBuilder();
        for (String code : List.of("meta-1", "meta-2", "meta-2")) {
            defaults.addParam(LisParamWithTypePB.newBuilder().setParam(
                LisParamPB.newBuilder().setParamCode(code).setParamName("预置")));
        }
        ProtoConfig config = mock(ProtoConfig.class);
        when(config.getConfig()).thenReturn(protoConfig.getConfig().toBuilder()
            .setLis(defaults).build());
        LisMetaService initializer = new LisMetaService(config, reader, params, external, locks);
        initializer.initialize();
        initializer.initialize();

        assertThat(service.getLisParams("{}").getParamList())
            .filteredOn(p -> p.getParamCode().equals("meta-1")).singleElement().satisfies(p -> {
                assertThat(p.getParamName()).isEqualTo("已配置");
                assertThat(p.getExternalParamCodeList()).containsExactly("OLD", "X");
                assertThat(p.getDisplayOrder()).isEqualTo(5);
            });
        assertThat(params.findById("meta-2").orElseThrow().getDisplayOrder())
            .isEqualTo(previousMax + 1);
        assertThat(service.updateLisParam("""
            {"param":{"paramCode":"meta-1","description":"新说明",
                      "externalParamCode":[" B ", "A", "", "B", "D,C"]}}
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(service.reorderLisParams("""
            {"param":[{"paramCode":"meta-2","displayOrder":1},
                      {"paramCode":"meta-1","displayOrder":2}]}
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        initializer.initialize();
        assertThat(service.updateLisParam("""
            {"param":{"paramCode":"meta-1","externalParamCode":["B","%s"]}}
            """.formatted("X".repeat(254))).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE.getNumber());
        assertThat(reader.externalCodes("meta-1")).containsExactly("B", "A", "D", "C");
        assertThat(params.findById("meta-1").orElseThrow().getParamDescription()).isEqualTo("新说明");
        assertThat(service.getLisParams("{}").getParamList())
            .filteredOn(p -> p.getParamCode().startsWith("meta-"))
            .extracting(LisParamPB::getParamCode).containsExactly("meta-2", "meta-1");
    }

    @Test
    void externalUpdateKeepsRangePresenceAndCannotRecreateDeletedDictionary() {
        ValueMetaPB meta = ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT)
            .setLowerLimit(GenericValuePB.newBuilder().setFloatVal(0)).setUnit("mmol/L").build();
        external.save(ExternalLisParam.builder().paramCode("meta-ext").paramName("外部编码")
            .typePb(ProtoUtils.encodeValueMeta(meta)).displayOrder(1)
            .dangerMax(ProtoUtils.encodeGenericValue(
                GenericValuePB.newBuilder().setFloatVal(10).build()))
            .dangerMin("").build());
        ExternalLisParamPB pb = reader.externalParams(Set.of("meta-ext")).get("meta-ext");
        assertThat(pb.getValueMeta().hasLowerLimit()).isTrue();
        assertThat(pb.getValueMeta().hasUpperLimit()).isFalse();
        assertThat(pb.hasDangerMin()).isFalse();
        assertThat(pb.getDangerMax().getFloatVal()).isEqualTo(10f);
        String update = ProtoUtils.protoToJson(UpdateExternalLisParamReq.newBuilder()
            .setParam(pb.toBuilder().setValueMeta(meta.toBuilder().setDecimalPlaces(3))).build());
        assertThat(service.updateExternalLisParam(update).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(service.reorderExternalLisParams("""
            {"param":[{"paramCode":"meta-ext","displayOrder":8}]}
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(service.getExternalLisParams("{}").getParamList())
            .filteredOn(p -> p.getParamCode().equals("meta-ext")).singleElement().satisfies(p -> {
                assertThat(p.getDisplayOrder()).isEqualTo(8);
                assertThat(p.getValueMeta())
                    .isEqualTo(meta.toBuilder().setDecimalPlaces(3).build());
                assertThat(p.hasDangerMin()).isFalse();
                assertThat(p.getDangerMax()).isEqualTo(pb.getDangerMax());
            });
        String delete = "{\"paramCode\":\"meta-ext\"}";
        assertThat(service.deleteExternalLisParam(delete).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(service.deleteExternalLisParam(delete).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(service.updateExternalLisParam(update).getRt().getCode())
            .isEqualTo(StatusCode.EXTERNAL_LIS_PARAM_NOT_FOUND_VALUE);
        assertThat(reader.externalParams(Set.of("meta-ext"))).isEmpty();
    }

    @Test
    void metadataChangesRollBackAfterFlushUnderTheSharedLock() {
        params.save(LisParam.builder().paramCode("meta-1").paramName("内部编码")
            .displayOrder(1).externalParamCode("K").build());
        LockExecutor failing = new LockExecutor(transactionManager, jdbc) {
            @Override
            public <T> T execute(Collection<String> keys, Supplier<T> action) {
                assertThat(keys).containsExactly(LockKeys.lisMetadata());
                return super.execute(keys, () -> {
                    action.get();
                    params.flush();
                    assertThat(jdbc.queryForObject(
                        "SELECT external_param_code FROM lis_params WHERE param_code = 'meta-1'",
                        String.class)).isEqualTo("K1");
                    throw new IllegalStateException("模拟保存失败");
                });
            }
        };
        LisMetaService failingService =
            new LisMetaService(protoConfig, reader, params, external, failing);
        assertThatThrownBy(() -> failingService.updateLisParam("""
            {"param":{"paramCode":"meta-1","externalParamCode":["K1"]}}
            """)).isInstanceOf(IllegalStateException.class).hasMessage("模拟保存失败");
        assertThat(reader.externalCodes("meta-1")).containsExactly("K");
        assertThat(service.updateLisParam("{").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
    }

    @Autowired private LisMetaService service;
    @Autowired private LisMetaReader reader;
    @Autowired private LisParamRepository params;
    @Autowired private ExternalLisParamRepository external;
    @Autowired private ProtoConfig protoConfig;
    @Autowired private LockExecutor locks;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
}
