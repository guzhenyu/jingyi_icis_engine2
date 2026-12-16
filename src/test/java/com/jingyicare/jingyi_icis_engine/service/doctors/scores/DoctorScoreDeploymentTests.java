package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

import com.google.protobuf.TextFormat;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreFactorMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.FactorScoreRangePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.FactorScoreRulePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.StrKeyValPB;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.doctors.ScoreUtils;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;

class DoctorScoreDeploymentTests {
    @ParameterizedTest
    @ValueSource(strings = {
        "config/pbtxt/icis_config.pb.txt",
        "config/pbtxt/hospitals/ah2_icis_config.pb.txt",
        "config/pbtxt/hospitals/xaxrmyy_icis_config.pb.txt",
        "config/pbtxt/hospitals/xnxrmyy_icis_config.pb.txt",
        "text_resources/icis_config.pb.txt"
    })
    void packagedConfigProvidesEachMenuOnceAndKeepsVersionsSeparate(String path)
        throws IOException
    {
        Resource primary = new ClassPathResource(path);
        Config.Builder raw = Config.newBuilder();
        TextFormat.getParser().merge(primary.getContentAsString(StandardCharsets.UTF_8), raw);
        assertThat(raw.hasDoctorScore()).as(path).isFalse();

        ProtoConfig loader = load(primary, "", SHARED);
        ConfigProtoService service = new ConfigProtoService(loader.getConfig(), null,
            new PatientEnums(loader), new MonEnums(loader));
        assertThat(service.getWebApiConfig().getDoctorScoreTypeList())
            .extracting(StrKeyValPB::getKey)
            .containsExactly("ApacheII", "Sofa", "Caprini", "Caprini2013", "Padua");
        DoctorScorePB scores = loader.getConfig().getDoctorScore();
        DoctorScorePB.Builder expected = DoctorScorePB.newBuilder();
        TextFormat.getParser().merge(SHARED.getContentAsString(StandardCharsets.UTF_8), expected);
        assertThat(scores).isEqualTo(expected.build());
        new DoctorScoreCatalog(scores);
        scores.getApacheIiRules().getRuleList().stream()
            .filter(rule -> !rule.getCode().equals("glasgow_coma_scale"))
            .forEach(this::verifyIntervals);
        scores.getSofaRules().getRuleList().forEach(this::verifyIntervals);
        assertThat(scores.getSofaMeta().getSofaParamList())
            .filteredOn(f -> f.getCode().equals("renal_creatinine"))
            .extracting(f -> f.getValueMeta().getUnit()).containsExactly("umol/L");
        assertThat(scores.getVteCaprini2013Meta().getOnePointRiskFactorList())
            .extracting(DoctorScoreFactorMetaPB::getCode)
            .containsOnlyOnce("obesity_bmi_25", "obesity_bmi_40");
        assertThat(scores.getVteCapriniMeta().getOnePointRiskFactorList())
            .extracting(DoctorScoreFactorMetaPB::getCode)
            .contains("obesity_bmi_25").doesNotContain("obesity_bmi_40");
    }

    @Test
    void externalMainUsesSharedScoresOrKeepsCustomMenusAndRules(@TempDir Path temp)
        throws IOException
    {
        Resource primary = new ClassPathResource("config/pbtxt/icis_config.pb.txt");
        Path external = temp.resolve("main.pb.txt");
        Files.writeString(external, "zone_id: \"Asia/Shanghai\"\n");
        DoctorScorePB defaults = load(primary, "", SHARED).getConfig().getDoctorScore();
        assertThat(load(primary, external.toString(), SHARED).getConfig().getDoctorScore())
            .isEqualTo(defaults);

        // 外置配置沿用旧版自定义菜单时，不能额外添加公共菜单或覆盖原有量表。
        DoctorScorePB custom = defaults.toBuilder().clearDoctorScoreType()
            .addDoctorScoreType(StrKeyValPB.newBuilder().setKey("Caprini").setVal("外科风险"))
            .clearVteCaprini2013Meta().build();
        Files.writeString(external, Config.newBuilder().setDoctorScore(custom).build().toString());
        DoctorScorePB with2013 = custom.toBuilder()
            .setVteCaprini2013Meta(defaults.getVteCaprini2013Meta()).build();
        assertThat(load(primary, external.toString(), SHARED).getConfig().getDoctorScore())
            .isEqualTo(with2013);

        // 主配置已包含两版字典，不应要求额外读取公共文件。
        DoctorScorePB.Builder explicit = with2013.toBuilder();
        explicit.getVteCaprini2013MetaBuilder().getOnePointRiskFactorBuilder(0)
            .setName("院内自定义项目名");
        Files.writeString(external, Config.newBuilder().setDoctorScore(explicit).build().toString());
        assertThat(load(primary, external.toString(), new ClassPathResource("unused.pb.txt"))
            .getConfig().getDoctorScore()).isEqualTo(explicit.build());
    }

    private ProtoConfig load(Resource primary, String external, Resource shared) {
        return new ProtoConfig(null, external, primary,
            new ClassPathResource("config/pbtxt/common_text.pb.txt"), null, null, null, null,
            new ClassPathResource("config/pbtxt/medication_config.pb.txt"),
            new ClassPathResource("config/pbtxt/nursing_order_config.pb.txt"), shared, null,
            StandardCharsets.UTF_8.name());
    }

    @Test
    void missingOrAmbiguousRulesNeverBecomeNormalZero() {
        FactorScoreRangePB above = FactorScoreRangePB.newBuilder()
            .setLowerBound(100).setIncludeLowerBound(true).setIsUpperUnbounded(true).build();
        FactorScoreRulePB.Builder rule = FactorScoreRulePB.newBuilder().addRange(above);
        assertThatThrownBy(() -> ScoreUtils.points("sample", 99, rule.build()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未匹配");
        rule.addRange(above);
        assertThatThrownBy(() -> ScoreUtils.points("sample", 100, rule.build()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重叠");
    }

    private void verifyIntervals(FactorScoreRulePB rule) {
        assertThat(rule.getRangeCount()).as(rule.getCode()).isPositive();
        // 校验每个临界点本身及最邻近的两个可表示浮点数。
        for (FactorScoreRangePB range : rule.getRangeList()) {
            for (float point : new float[]{range.getLowerBound(), range.getUpperBound()}) {
                for (float value : new float[]{Math.nextDown(point), point, Math.nextUp(point)}) {
                    assertThat(ScoreUtils.points(rule.getCode(), value, rule))
                        .as(rule.getCode()).isBetween(0, 6);
                }
            }
        }
    }

    private static final Resource SHARED =
        new ClassPathResource("config/pbtxt/doctor_score.pb.txt");
}
