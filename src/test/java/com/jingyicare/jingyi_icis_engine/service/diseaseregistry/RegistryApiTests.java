package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.SOFAScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.DeptDiseaseRegistrySettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.DiseaseRegistrySettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Admission;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryEnums.Feature;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistrySnapshotReader.ReadResult;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.disease.DiseaseRegistrySettingsService;

class RegistryApiTests {
    @BeforeEach
    void setUp() {
        when(access.permissions("D")).thenReturn(new RegistryAccess.Permissions(true, true));
        when(access.permissions("X")).thenReturn(RegistryAccess.NONE);
        when(settings.getLisVoidedStatuses()).thenReturn(List.of("已作废"));
        when(lis.mappings(any())).thenReturn(Map.of("lis_LAC", List.of("LAC")));
        when(metadata.getMonitoringParams(eq("D"), any())).thenAnswer(call -> {
            Set<String> codes = call.getArgument(1);
            return RegistryEnums.FEATURES.stream().filter(f -> codes.contains(f.code()))
                .collect(Collectors.toMap(Feature::code, f -> {
                    MonitoringParamPB.Builder p = MonitoringParamPB.newBuilder()
                        .setCode(f.code()).setName(f.label());
                    p.getValueMetaBuilder().setValueType(TypeEnumPB.FLOAT).setUnit(f.unit());
                    return p.build();
                }));
        });
        when(admissions.find(eq("D"), any(), any(), any(), anyInt())).thenReturn(List.of(
            patient(1, "脓毒症"), patient(2, "肺炎"), patient(3, "肺炎"), patient(4, "肺炎"),
            patient(5, "其他")));
        when(snapshots.read(anyLong(), any(), any(), any(), any(), any(), any(), anyInt(), any()))
            .thenAnswer(call -> facts(call.getArgument(0)));
    }

    @Test
    void returnsNoStoreOptionsAndUnionsDiagnosisWithAllSelectedSuspectCriteria()
        throws Exception {
        JsonNode options = send("options", "{\"deptId\":\"D\"}");
        assertThat(options.path("features").size()).isEqualTo(10);
        assertThat(options.path("diseases").size()).isEqualTo(4);
        JsonNode data = send("query", REQUEST);
        assertThat(data.at("/rt/code").intValue()).isZero();
        assertThat(data.path("scanned").intValue()).isEqualTo(5);
        JsonNode rows = data.path("rows");
        assertThat(rows.size()).isEqualTo(2);
        assertThat(rows.at("/0/reason").textValue()).isEqualTo("诊断文本");
        assertThat(rows.at("/1/reason").textValue()).contains("疑似", "关键词", "SOFA", "乳酸");
        assertThat(rows.at("/1/sofa").intValue()).isEqualTo(5);
        assertThat(rows.at("/1/observations/0/values/hr").textValue()).isEqualTo("82");
        assertThat(rows.at("/1/observations/0/values/temperature").textValue()).isEqualTo("38.2");
        assertThat(data.toString()).doesNotContain("his-link", "scoredBy", "recordId");
    }

    @Test
    void changedOrForgedDepartmentSettingsAreRejectedBeforeReadingPatients() throws Exception {
        String initial = send("options", "{\"deptId\":\"D\"}")
            .at("/diseases/0/version").asText();
        when(settings.getDiseaseRegistrySettingsPB("D")).thenReturn(
            DeptDiseaseRegistrySettingsPB.newBuilder()
                .addDiseases(DiseaseRegistrySettingsPB.newBuilder().setDisease("SEPSIS")
                    .addColumns("diagnosis").addFeatures("hr").addKeywords("脓毒症"))
                .build());
        JsonNode disease = send("options", "{\"deptId\":\"D\"}").at("/diseases/0");
        assertThat(disease.at("/settings/maskName").asBoolean()).isTrue();
        ObjectNode request = (ObjectNode) mapper.readTree(REQUEST);
        assertChanged(request);
        request.put("settingsVersion", initial);
        assertChanged(request);
        request.put("settingsVersion", disease.get("version").asText());
        request.putArray("features").add("hr");
        assertChanged(request);
        request.putArray("columns").add("diagnosis");
        request.putArray("features").add("temperature");
        assertChanged(request);
        request.putArray("features");
        request.putArray("keywords").add("肺炎");
        assertChanged(request);
        verifyNoInteractions(admissions, snapshots);

        // 医生可以在本次查询取消稠密特征并修改疑似条件，不改变科室设置。
        request.putArray("keywords").add("脓毒症");
        request.putArray("suspectKeywords").add("其他");
        JsonNode result = send("query", request.toString());
        assertThat(result.at("/rt/code").asInt(-1)).isZero();
        assertThat(result.path("features").isEmpty()).isTrue();
        assertThat(result.path("rows").size()).isEqualTo(2);
        assertThat(result.at("/rows/1/diagnosis").asText()).contains("其他");
        assertThat(result.path("rows").toString()).doesNotContain("示例", "XM00");
    }

    private void assertChanged(ObjectNode request) throws Exception {
        JsonNode data = send("query", request.toString());
        assertThat(data.at("/rt/code").asInt()).isNotZero();
        assertThat(data.path("changed").asBoolean()).isTrue();
        assertThat(data.path("rows").isEmpty()).isTrue();
    }

    @Test
    void hidingNameAlsoStripsNarrativeAndOmittedIdentifiers() throws Exception {
        String request = REQUEST.replace("\"name\",", "").replace("\"mrn\",", "");
        JsonNode data = send("query", request);
        assertThat(data.path("rows").size()).isEqualTo(2);
        assertThat(data.toString()).doesNotContain("示例甲", "示例乙", "XM00");
    }

    @Test
    void noLactateMappingDoesNotSuppressDirectMatchesOrBroadenSuspects() throws Exception {
        when(lis.mappings(any())).thenReturn(Map.of());
        JsonNode data = send("query", REQUEST);
        assertThat(data.path("rows").size()).isOne();
        assertThat(data.path("warnings").toString()).contains("血乳酸映射");
    }

    @Test
    void unauthorizedAndMalformedQueriesDoNotReadPatients() throws Exception {
        JsonNode data = send("query", REQUEST.replace("\"D\"", "\"X\""));
        assertThat(data.at("/rt/code").intValue())
            .isEqualTo(StatusCode.NO_PERMISSION_TO_OPERATE_VALUE);
        assertThat(send("query", "{").at("/rt/code").intValue())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(send("query", REQUEST.replace("\"hr\"", "\"other\""))
            .at("/rt/code").intValue()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        verifyNoInteractions(admissions, snapshots);
    }

    @Test
    void overflowAfterAnEarlierMatchKeepsAllSummariesWithoutPartialObservations()
        throws Exception {
        ReadResult second = facts(2L);
        when(snapshots.read(eq(2L), any(), any(), any(), any(), any(), any(), anyInt(), any()))
            .thenReturn(new ReadResult(second.days(), true));
        JsonNode data = send("query", REQUEST);
        assertThat(data.path("rows").size()).isEqualTo(2);
        assertThat(data.path("features").isEmpty()).isTrue();
        assertThat(data.at("/rows/0/observations").isEmpty()).isTrue();
        assertThat(data.at("/rows/1/observations").isEmpty()).isTrue();
        assertThat(data.path("warnings").toString()).contains("10 万");
    }

    JsonNode send(String path, String body) throws Exception {
        String json = mvc.perform(post("/api/diseaseregistry/" + path)
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(json);
    }

    private Admission patient(int id, String diagnosis) {
        String name = "示例" + "甲乙丙丁戊".charAt(id - 1);
        return new Admission(id, name, id == 1 ? "男" : "女", 52 + id, "XM00" + id,
            "his-link", T, T.plusHours(12), name + "，" + diagnosis, List.of());
    }

    private ReadResult facts(long pid) {
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder().setPid(pid);
        for (int i = 0; i < 2; i++) {
            String time = T.plusHours(2 + i * 4).toString() + "Z";
            day.getDoctorScoreBuilder().addSofaBuilder().setId(i + 1).setPid(pid)
                .setScoredAtIso8601(time).setScore(SOFAScorePB.newBuilder()
                    .setSofaScore(i == 0 ? 3 : pid == 3 ? 4 : 5))
                .getAssessmentBuilder().setComplete(true);
            day.getObservationBuilder().addRecordBuilder().setRecordId(i + 1)
                .setParamCode("hr").setEffectiveTimeIso8601(time)
                .getRecordedValueBuilder().getValueBuilder().setFloatVal(82 + i);
            day.getObservationBuilder().addRecordBuilder().setRecordId(i + 3)
                .setParamCode("temperature").setEffectiveTimeIso8601(time)
                .getRecordedValueBuilder().getValueBuilder().setFloatVal(38.2f);
        }
        day.addLisItemsBuilder().setReportId("r").setHisPid("his-link")
            .setAuthTimeIso8601(T.plusHours(2) + "Z").addResultsBuilder()
            .setId(1).setExternalParamCode("LAC").setUnit("mmol/L")
            .setResultStr(pid == 4 ? "1.5" : "2");
        return new ReadResult(List.of(day.build()), false);
    }

    static final String REQUEST = """
        {"deptId":"D","disease":"SEPSIS","startDate":"2025-03-12","endDate":"2025-03-12",
         "statuses":[],"hours":null,"keywords":["脓毒症"],"suspect":true,
         "suspectKeywords":["感染","肺炎"],"sofaRise":true,"lactate":true,
         "features":["hr","respiratory_rate","temperature"],
         "columns":["name","gender","age","mrn","diagnosis","admissionTime","sofaTime","sofa"]}
        """;
    private static final LocalDateTime T = LocalDateTime.of(2025, 3, 12, 1, 30);
    private final RegistryAccess access = mock(RegistryAccess.class);
    private final RegistryAdmissionReader admissions = mock(RegistryAdmissionReader.class);
    private final RegistrySnapshotReader snapshots = mock(RegistrySnapshotReader.class);
    private final DeptMonMetaReader metadata = mock(DeptMonMetaReader.class);
    private final LisMetaReader lis = mock(LisMetaReader.class);
    private final SettingsStore settings = mock(SettingsStore.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new RegistryController(
        new RegistryService(access, admissions, snapshots, metadata, lis, settings,
            new DiseaseRegistrySettingsService(settings, null, null),
            Config.newBuilder().setZoneId("Asia/Shanghai").build()))).build();
}
