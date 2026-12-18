package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.util.List;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryEnums.Feature;
import com.jingyicare.jingyi_icis_engine.service.settings.disease.DiseaseRegistrySettingsService;

/** 实验接口不改变通用协议。一次查询同时提供表格和两种下载所依据的数据。 */
public record RegistryResponse(Status rt, List<Row> rows, List<String> warnings, int scanned,
                               List<Feature> features, boolean changed) {
    public record Status(int code, String msg) {}

    record Options(Status rt, List<DiseaseRegistrySettingsService.Item> diseases,
                   List<Feature> features, String zoneId, boolean canQuery) {}

    record Row(String name, String gender, Integer age, String mrn, String diagnosis,
               String admissionTime, String sofaTime, Integer sofa, String reason,
               List<Observation> observations) {
        Row withoutObservations() {
            return new Row(name, gender, age, mrn, diagnosis, admissionTime,
                sofaTime, sofa, reason, List.of());
        }
    }

    record Observation(String time, Map<String, String> values) {}

    static RegistryResponse failure(StatusCode code, String message) {
        return new RegistryResponse(new Status(code.getNumber(), message),
            List.of(), List.of(), 0, List.of(), false);
    }

    static RegistryResponse settingsChanged() {
        Status status = new Status(StatusCode.INVALID_PARAM_VALUE_VALUE,
            "科室专病库配置已变化，请重新加载配置后查询");
        return new RegistryResponse(status, List.of(), List.of(), 0, List.of(), true);
    }

    static final Status OK = new Status(StatusCode.OK_VALUE, "");
    static final Status DENIED = new Status(StatusCode.NO_PERMISSION_TO_OPERATE_VALUE,
        "当前账号无权访问该科室的专病库");
}
