package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Admission;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryEnums.Feature;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryResponse.Observation;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryResponse.Options;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryResponse.Row;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistrySnapshotReader.ReadResult;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.disease.DiseaseRegistrySettingsService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 同次筛选共享 PostgreSQL 只读视图。查询和导出不写配置、快照或患者记录。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ,
    propagation = Propagation.REQUIRES_NEW)
public class RegistryService {
    public Options options(String deptId) {
        RegistryAccess.Permissions permissions = access.permissions(deptId);
        if (!permissions.metadata()) {
            return new Options(RegistryResponse.DENIED, List.of(), List.of(), "", false);
        }
        try {
            List<DiseaseRegistrySettingsService.Item> diseases = registrySettings.list(deptId);
            Map<String, MonitoringParamPB> params =
                metadata.getMonitoringParams(deptId, RegistryEnums.CODES);
            return new Options(RegistryResponse.OK, diseases,
                features(RegistryEnums.CODES, params), config.getZoneId(), permissions.query());
        } catch (DiseaseRegistrySettingsService.Corrupt error) {
            return new Options(new RegistryResponse.Status(StatusCode.INTERNAL_EXCEPTION_VALUE,
                error.getMessage()), List.of(), List.of(), "", false);
        }
    }

    public RegistryResponse query(RegistryQuery.Request request) {
        if (!access.permissions(request.deptId()).query()) {
            return RegistryResponse.failure(StatusCode.NO_PERMISSION_TO_OPERATE,
                RegistryResponse.DENIED.msg());
        }
        try {
            RegistryQuery query = request.validate(config.getZoneId());
            DiseaseRegistrySettingsService.Item current = registrySettings.list(query.deptId())
                .stream().filter(item -> item.id().equals(query.disease()))
                .findFirst().orElseThrow();
            if (!request.matches(current)) return RegistryResponse.settingsChanged();
            return search(query, TimeUtils.getNowUtc().truncatedTo(ChronoUnit.MICROS));
        } catch (DiseaseRegistrySettingsService.Corrupt error) {
            return RegistryResponse.failure(StatusCode.INTERNAL_EXCEPTION, error.getMessage());
        } catch (RegistryQuery.Rejected rejected) {
            return RegistryResponse.failure(StatusCode.INVALID_PARAM_VALUE, rejected.getMessage());
        }
    }

    private RegistryResponse search(RegistryQuery query, LocalDateTime now) {
        List<Admission> candidates = admissions.find(query.deptId(), query.start(), query.end(),
            query.statuses(), MAX_ADMISSIONS + 1);
        RegistryQuery.check(candidates.size() <= MAX_ADMISSIONS,
            "候选超过 5000 次入科，请缩小入科日期范围或选择在科状态");
        Set<String> warnings = new LinkedHashSet<>();
        Map<String, MonitoringParamPB> params =
            metadata.getMonitoringParams(query.deptId(), query.features());
        if (!params.keySet().containsAll(query.features())) {
            warnings.add("所选观察项在本科室字典中有缺失，对应稠密特征已留空。");
        }
        RegistryLactate lactate = query.lactate()
            ? RegistryLactate.load(lis, settings, warnings) : null;
        List<Row> rows = new ArrayList<>();
        int remaining = MAX_POINTS;
        boolean dense = !query.features().isEmpty();
        long daysLeft = MAX_DAYS;
        for (Admission patient : candidates) {
            RegistryWindow window = RegistryWindow.of(patient, query.hours(), now,
                config.getZoneId());
            if (!window.start().isBefore(window.end())) {
                warnings.add("已跳过入科时间晚于出科时间或当前时间的记录。");
                continue;
            }
            RegistryDiagnosis diagnosis = RegistryDiagnosis.match(query, patient, window);
            if (!diagnosis.eligible(query)) continue;
            boolean checkSuspect = diagnosis.direct().isEmpty();
            EnumSet<Kind> kinds = EnumSet.noneOf(Kind.class);
            if (checkSuspect && query.lactate()) {
                if (lactate.codes().isEmpty()) continue;
                if (patient.encounterId().isBlank()) {
                    warnings.add("部分患者缺少 HIS 就诊号，无法按 LIS 血乳酸筛选。");
                    continue;
                }
                kinds.add(Kind.LIS_ITEM);
            }
            if (query.showSofa() || checkSuspect && query.sofaRise()) kinds.add(Kind.DOCTOR_SCORE);
            if (dense && !params.isEmpty()) kinds.add(Kind.OBSERVATION);
            if (!kinds.isEmpty()) {
                daysLeft -= 1 + Duration.between(window.start(), window.end().minusNanos(1))
                    .toDays();
                RegistryQuery.check(daysLeft >= 0,
                    "观察范围累计超过 5000 患者日，请缩小入科日期或限制入科后小时数");
            }
            ReadResult read = snapshots.read(patient.pid(), query.deptId(), window.start(),
                window.end(), now, kinds, params.keySet(), remaining, warnings);
            List<PatientSnapshotPB> days = read.days();
            RegistrySofa scores = RegistrySofa.collect(patient.pid(), window, days, warnings);
            if (checkSuspect && query.sofaRise() && !scores.rose()) continue;
            if (checkSuspect && query.lactate()
                && !lactate.matches(patient.encounterId(), window, days, warnings)) continue;
            // 超限只停用本次稠密下载。不得返回截断数据，也不能丢掉原始表格。
            if (read.overflow()) {
                dense = false;
                rows.replaceAll(Row::withoutObservations);
                warnings.add("观察时点超过 10 万，本次仅提供原始表格。请缩小范围后再下载稠密特征。");
            }
            List<Observation> points = dense
                ? RegistryObservations.collect(window, days, params, warnings) : List.of();
            remaining -= points.size();
            rows.add(row(query, patient, diagnosis, window, scores, points));
        }
        return new RegistryResponse(RegistryResponse.OK, rows, List.copyOf(warnings),
            candidates.size(), dense ? features(query.features(), params) : List.of(), false);
    }

    private static Row row(
        RegistryQuery query, Admission patient, RegistryDiagnosis diagnosis, RegistryWindow window,
        RegistrySofa scores, List<Observation> points
    ) {
        String reason = diagnosis.direct();
        if (reason.isEmpty()) {
            List<String> conditions = new ArrayList<>();
            if (diagnosis.suspectMatch()) conditions.add("关键词");
            if (query.sofaRise()) conditions.add("SOFA 升高 ≥2");
            if (query.lactate()) conditions.add("乳酸 ≥2");
            reason = "疑似 · " + String.join(" + ", conditions);
        }
        Set<String> fields = query.columns();
        String text = fields.contains("diagnosis") ? diagnosis.text() : "";
        if (!fields.contains("name") && !patient.name().isBlank()) {
            text = text.replace(patient.name().strip(), "[姓名已移除]");
        }
        RegistrySofa.Score peak = scores.peak();
        return new Row(fields.contains("name") ? patient.name() : "",
            fields.contains("gender") ? patient.gender() : "",
            fields.contains("age") ? patient.age() : null,
            fields.contains("mrn") ? patient.mrn() : "", text,
            fields.contains("admissionTime") ? window.display(patient.admitted()) : "",
            fields.contains("sofaTime") && peak != null ? window.display(peak.at()) : "",
            fields.contains("sofa") && peak != null ? peak.value() : null, reason, points);
    }

    private static List<Feature> features(
        Set<String> codes, Map<String, MonitoringParamPB> params
    ) {
        return RegistryEnums.FEATURES.stream().filter(f -> codes.contains(f.code()))
            .map(f -> f.configured(params.get(f.code()))).toList();
    }

    private static final int MAX_ADMISSIONS = 5000;
    private static final int MAX_DAYS = 5000;
    private static final int MAX_POINTS = 100_000;
    private final RegistryAccess access;
    private final RegistryAdmissionReader admissions;
    private final RegistrySnapshotReader snapshots;
    private final DeptMonMetaReader metadata;
    private final LisMetaReader lis;
    private final SettingsStore settings;
    private final DiseaseRegistrySettingsService registrySettings;
    private final Config config;
}
