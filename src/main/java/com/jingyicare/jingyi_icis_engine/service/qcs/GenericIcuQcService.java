package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.service.qcs.QcMetric.*;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.patients.BedConfig;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSepticShock.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.scores.PatientScoreRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.DepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader.ApacheScore;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientService;
import com.jingyicare.jingyi_icis_engine.service.qcs.QcSeries.Mode;
import com.jingyicare.jingyi_icis_engine.service.settings.IcuQcConfigService;
import com.jingyicare.jingyi_icis_engine.service.therapies.SepsisAndSepticShockBundleService;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
@Transactional(readOnly = true)
public class GenericIcuQcService {
    public GenericIcuQcService(ConfigProtoService proto, IcuQcConfigService settings,
        PatientService patientService, PatientReader reader,
        SepsisAndSepticShockBundleService bundles, BedUtilizationCalc beds,
        DepartmentRepository departments, StaffBedCalc staff, DoctorScoreQcReader doctorScores,
        PatientScoreRepository nursingScores, ReadmissionCalc readmissions,
        PathogenCalc pathogen) {
        this.zone = proto.getConfig().getZoneId();
        this.messages = proto.getConfig().getText().getStatusCodeMsgList();
        this.settings = settings;
        this.patientService = patientService;
        this.reader = reader;
        this.bundles = bundles;
        this.beds = beds;
        this.departments = departments;
        this.staff = staff;
        this.doctorScores = doctorScores;
        this.nursingScores = nursingScores;
        this.readmissions = readmissions;
        this.pathogen = pathogen;
    }

    public GetGenericIcuQcResp getGenericIcuQc(String json) {
        Report report = query(json, Mode.LEGACY);
        return LegacyQcMapper.toLegacyPB(report.rt(), report.config(), report.results());
    }

    public GetIcuQcSummaryResp getIcuQcSummary(String json) {
        Report report = query(json, Mode.SUMMARY);
        GetIcuQcSummaryResp.Builder response = GetIcuQcSummaryResp.newBuilder().setRt(report.rt());
        Map<String, QcItemPB> items = new HashMap<>();
        for (QcItemPB item : report.config().getItemList()) items.putIfAbsent(item.getCode(), item);
        report.results().forEach((metric, series) -> response.addMetric(QcMapper.toSummaryPB(
            metric, items.getOrDefault(metric.code, QcItemPB.getDefaultInstance()),
            report.config(), series, report.errors().get(metric))));
        return response.build();
    }

    public GetIcuQcDetailResp getIcuQcDetail(String json) {
        Report report = query(json, Mode.DETAIL);
        if (report.results().isEmpty()) {
            return GetIcuQcDetailResp.newBuilder().setRt(report.rt()).build();
        }
        Map.Entry<QcMetric, QcSeries> entry = report.results().entrySet().iterator().next();
        return QcMapper.toDetailPB(report.rt(), entry.getKey(), entry.getValue().total());
    }

    private Report query(String json, Mode mode) {
        GetGenericIcuQcReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, GetGenericIcuQcReq.newBuilder());
        } catch (Exception e) {
            return error(StatusCode.PARSE_JSON_FAILED);
        }
        boolean legacy = mode == Mode.LEGACY;
        LocalDateTime start = parseTime(req.getQueryStartIso8601(), mode);
        LocalDateTime end = parseTime(req.getQueryEndIso8601(), mode);
        if (start == null || end == null) return error(StatusCode.INVALID_TIME_FORMAT);
        LocalDateTime now = TimeUtils.roundToMicros(TimeUtils.getNowUtc());
        if (end.isAfter(now)) end = now;
        if (!end.isAfter(start) || start.isBefore(TimeUtils.getMin())) {
            return error(StatusCode.INVALID_TIME_RANGE);
        }
        if (mode == Mode.DETAIL && req.getItemCodeCount() != 1) {
            return error(StatusCode.INVALID_QC_ITEM_CODE);
        }
        Set<String> codes = new HashSet<>(req.getItemCodeList());
        if (legacy) codes.removeIf(String::isBlank);
        boolean all = codes.isEmpty();

        IcuQcConfigPB config = legacy ? settings.getIcuQcConfigPb()
            : settings.getReportConfig().orElse(null);
        if (config == null) return error("质控配置损坏，请先核对系统设置");
        List<String> depts = departments(req.getDeptId(), config);
        if (depts.isEmpty()) return error(StatusCode.DEPARTMENT_NOT_FOUND);

        // 局部快照贯穿一次查询。未接入项仅有目录，不读取任何患者数据。
        Map<QcMetric, QcSeries> results = new LinkedHashMap<>();
        for (QcMetric metric : QcMetric.values()) {
            if (!all && !codes.remove(metric.code)) continue;
            boolean ready = legacy ? metric.legacyImplemented()
                : metric.status(config) == IcuQcStatusPB.ICU_QC_LOCAL;
            if (!ready && mode == Mode.DETAIL) return error(StatusCode.INVALID_QC_ITEM_CODE);
            results.put(metric, ready
                ? new QcSeries(start, end, zone, mode)
                : null);
        }
        if (!legacy && !codes.isEmpty()) return error(StatusCode.INVALID_QC_ITEM_CODE);
        Map<QcMetric, String> errors = new EnumMap<>(QcMetric.class);
        if (results.get(DOCTOR) != null) {
            staff.calculate(depts, config.getDoctorRoleIdList(), /* OUT */ results.get(DOCTOR));
        }
        if (results.get(NURSE) != null) {
            staff.calculate(depts, config.getNurseRoleIdList(), /* OUT */ results.get(NURSE));
        }
        boolean needsPatients = results.entrySet().stream().anyMatch(e ->
            e.getValue() != null && e.getKey() != DOCTOR && e.getKey() != NURSE);
        if (needsPatients) {
            List<PatientRecord> records;
            boolean scores = results.containsKey(APACHE) || results.containsKey(SMR)
                || results.containsKey(DVT);
            if (legacy) {
                // 原患者接口为严格大于起点。医生评分包含出科时刻。
                LocalDateTime from = scores ? start.minusNanos(1_000) : start;
                records = new ArrayList<>();
                for (String dept : depts) {
                    records.addAll(patientService.getPatientRecords(dept, from, end));
                }
                records.sort(Comparator.comparing(PatientRecord::getAdmissionTime,
                    Comparator.nullsLast(Comparator.naturalOrder())));
            } else {
                LocalDateTime until = results.containsKey(RETURN) ? end.plusHours(48) : end;
                if (until.isAfter(now)) until = now;
                records = reader.findQcPatients(depts, start, until);
                if (results.containsKey(RETURN)) {
                    readmissions.calculate(records, /* OUT */ results.get(RETURN));
                }
                // 观察期内新入科者只能作为重返证据，不得进入其他指标的队列。
                LocalDateTime cutoff = end;
                records = records.stream()
                    .filter(p -> p.getAdmissionTime().isBefore(cutoff)).toList();
            }
            if (scores) {
                calculateDoctorScores(records, config, /* OUT */ results, errors);
                if (!errors.isEmpty() && mode != Mode.SUMMARY) {
                    return error(errors.values().iterator().next());
                }
            }
            List<PatientRecord> patients = records.stream()
                .filter(p -> !PatientEnums.ADMISSION_STATUS_DISCHARGED.equals(
                    p.getAdmissionStatus()) || p.getDischargeTime() == null
                    || p.getDischargeTime().isAfter(start))
                .toList();
            if (results.get(BED) != null) {
                try {
                    calculateBeds(depts, patients, config, /* OUT */ results.get(BED));
                } catch (BedUtilizationCalc.InvalidBedMapping e) {
                    if (mode != Mode.SUMMARY) return error(e.getMessage());
                    errors.put(BED, e.getMessage());
                }
            }
            if (results.get(BUNDLE) != null) {
                calculateBundle(patients, config.getSepsisSepticShockDiagnosis(), legacy,
                    /* OUT */ results.get(BUNDLE));
            }
            if (results.get(PATHOGEN) != null) {
                try {
                    pathogen.calculate(patients, config.getPreAntibioticPathogenTestRate(),
                        /* OUT */ results.get(PATHOGEN));
                } catch (PathogenCalc.InvalidData e) {
                    if (mode == Mode.DETAIL) return error(e.getMessage());
                    errors.put(PATHOGEN, e.getMessage());
                }
            }
            if (results.get(PAIN) != null || results.get(SEDATION) != null) {
                calculateNursing(patients, config, legacy, /* OUT */ results);
            }
            if (results.get(UNPLANNED) != null && !PatientMetricCalc.unplanned(
                patients, legacy, /* OUT */ results.get(UNPLANNED))) {
                String warning = "手术患者缺少计划转入标记，无法区分未知和非计划。";
                if (mode == Mode.DETAIL) return error(warning);
                errors.put(UNPLANNED, warning);
            }
            if (legacy && results.get(RETURN) != null) {
                readmissions.calculateLegacy(patients, /* OUT */ results.get(RETURN));
            }
        }
        ReturnCode ok = ReturnCodeUtils.getReturnCode(messages, StatusCode.OK);
        return new Report(ok, config, results, errors);
    }

    private LocalDateTime parseTime(String text, Mode mode) {
        try {
            if (mode == Mode.SUMMARY && text.matches("[0-9]{4}-[0-9]{2}")) {
                return TimeUtils.getUtcFromLocalDateTime(
                    YearMonth.parse(text).atDay(1).atStartOfDay(), zone);
            }
            LocalDateTime value = TimeUtils.fromIso8601String(text, "UTC");
            return mode == Mode.LEGACY ? value : TimeUtils.roundToMicros(value);
        } catch (DateTimeException e) {
            return null;
        }
    }

    private List<String> departments(String dept, IcuQcConfigPB config) {
        if (dept.isBlank()) return List.of();
        Set<String> configured = config.getStatsDeptIdList().stream()
            .filter(id -> !id.isBlank()).collect(Collectors.toCollection(LinkedHashSet::new));
        if ("0".equals(dept)) {
            if (!configured.isEmpty()) return List.copyOf(configured);
            return departments.findByIsDeletedFalse().stream().map(Department::getDeptId).toList();
        }
        if (!configured.isEmpty() && !configured.contains(dept)) return List.of();
        return departments.findByDeptIdAndIsDeletedFalse(dept).isPresent()
            ? List.of(dept) : List.of();
    }

    private void calculateDoctorScores(List<PatientRecord> patients, IcuQcConfigPB config,
        /* OUT */ Map<QcMetric, QcSeries> results, Map<QcMetric, String> errors) {
        List<Long> ids = ids(patients);
        if (results.containsKey(APACHE) || results.containsKey(SMR)) {
            try {
                Map<Long, ApacheScore> first = PatientMetricCalc.firstScores(
                    patients, doctorScores.apacheScores(ids));
                if (results.containsKey(APACHE)) {
                    PatientMetricCalc.apache(patients, first,
                        config.getApache2Over15AdmissionRate().getCountByAdmissionTime(),
                        /* OUT */ results.get(APACHE));
                }
                if (results.containsKey(SMR)) {
                    PatientMetricCalc.mortality(patients, first, /* OUT */ results.get(SMR));
                }
            } catch (DoctorScoreQcReader.InvalidData e) {
                log.error("读取 APACHE II 评分失败", e);
                if (results.containsKey(APACHE)) errors.put(APACHE, e.getMessage());
                if (results.containsKey(SMR)) errors.put(SMR, e.getMessage());
            }
        }
        if (results.containsKey(DVT)) {
            try {
                PatientMetricCalc.dvt(patients, doctorScores.vteExecutions(ids),
                    /* OUT */ results.get(DVT));
            } catch (DoctorScoreQcReader.InvalidData e) {
                log.error("读取 VTE 执行记录失败", e);
                errors.put(DVT, e.getMessage());
            }
        }
    }

    private void calculateNursing(List<PatientRecord> patients, IcuQcConfigPB config,
        boolean legacy, /* OUT */ Map<QcMetric, QcSeries> results) {
        Set<String> pain = results.get(PAIN) == null ? Set.of()
            : new LinkedHashSet<>(config.getPainScoreGroupCodeList());
        Set<String> sedation = results.get(SEDATION) == null ? Set.of()
            : new LinkedHashSet<>(config.getSedationScoreGroupCodeList());
        Set<String> groups = new LinkedHashSet<>(pain);
        groups.addAll(sedation);
        Map<Long, List<PatientScore>> painScores = new HashMap<>();
        Map<Long, List<PatientScore>> sedationScores = new HashMap<>();
        List<Long> ids = ids(patients);
        if (!groups.isEmpty() && !ids.isEmpty()) {
            QcSeries range = results.get(PAIN) == null ? results.get(SEDATION) : results.get(PAIN);
            List<PatientScore> rows = legacy
                ? nursingScores.findByPidInAndScoreGroupCodeInAndIsDeletedFalse(
                    ids, List.copyOf(groups))
                : nursingScores.findQcAssessments(ids, List.copyOf(groups),
                    range.start(), range.end());
            for (PatientScore row : rows) {
                if (pain.contains(row.getScoreGroupCode())) {
                    painScores.computeIfAbsent(row.getPid(), key -> new ArrayList<>()).add(row);
                }
                if (sedation.contains(row.getScoreGroupCode())) {
                    sedationScores.computeIfAbsent(row.getPid(), key -> new ArrayList<>()).add(row);
                }
            }
        }
        if (results.get(PAIN) != null) {
            PatientMetricCalc.nursing(patients, painScores, legacy, /* OUT */ results.get(PAIN));
        }
        if (results.get(SEDATION) != null) {
            PatientMetricCalc.nursing(patients, sedationScores, legacy,
                /* OUT */ results.get(SEDATION));
        }
    }

    private void calculateBeds(List<String> depts, List<PatientRecord> patients,
        IcuQcConfigPB config, /* OUT */ QcSeries series) {
        Map<String, List<PatientRecord>> byDept = patients.stream()
            .collect(Collectors.groupingBy(PatientRecord::getDeptId));
        for (String dept : depts) {
            List<QcICUBedUtilizationRatioPB> rates = beds.calcRates(dept,
                byDept.getOrDefault(dept, List.of()), series.start(), series.end(), zone,
                config.getBedUtilization().getSharedDayMode(), series.mode());
            for (QcICUBedUtilizationRatioPB rate : rates) {
                QcMapper.addBedRate(dept, rate, series.details(), /* OUT */ series.total());
                if (series.months().isEmpty()) continue;
                LocalDateTime at = TimeUtils.fromIso8601String(rate.getMonthIso8601(), "UTC");
                QcBucket month = series.months().get(series.index(at));
                QcMapper.addBedRate(dept, rate, series.details(), /* OUT */ month);
            }
        }
    }

    private void calculateBundle(List<PatientRecord> patients,
        SepsisSepticShockDiagnosisConfigPB config, boolean legacy, /* OUT */ QcSeries series) {
        List<PatientRecord> admissions = patients.stream()
            .filter(patient -> series.contains(patient.getAdmissionTime())).toList();
        List<SepsisAndSepticShockCasePB> cases = legacy
            ? bundles.buildSepticShockCasesReadOnly(ids(patients))
            : bundles.buildSepticShockCasesReadOnly(ids(admissions), config);
        Map<Long, SepsisAndSepticShockBundlePB> byPid = new HashMap<>();
        for (SepsisAndSepticShockCasePB item : cases) {
            if (item.hasBundle()) byPid.putIfAbsent(item.getBundle().getPid(), item.getBundle());
        }
        Map<String, Map<String, BedConfig>> byDept = new HashMap<>();
        for (PatientRecord patient : admissions) {
            SepsisAndSepticShockBundlePB bundle = byPid.get(patient.getId());
            if (bundle == null || !bundle.getNeedBundle()) continue;
            boolean done = SepsisAndSepticShockBundleService
                .isSepticShockBundleCompletedForQc(bundle, config.getAlarmFilter());
            series.total().add(done ? 1 : 0, 1);
            QcBucket month = series.month(patient.getAdmissionTime());
            if (month != null) month.add(done ? 1 : 0, 1);
            if (!series.details()) continue;
            Map<String, BedConfig> mapping = byDept.computeIfAbsent(
                patient.getDeptId(), reader::getBedConfigMap);
            BedConfig bed = mapping == null ? null : mapping.get(patient.getHisBedNumber());
            String number = bed == null || bed.getDisplayBedNumber() == null
                || bed.getDisplayBedNumber().isBlank() ? patient.getHisBedNumber()
                : bed.getDisplayBedNumber();
            IcuQcSepticShockBundleCompletionRateDetailPB row =
                IcuQcSepticShockBundleCompletionRateDetailPB.newBuilder()
                    .setPatient(QcMapper.toPatientPB(patient, series.total()))
                    .setDisplayBedNumber(number == null ? "" : number)
                    .setBundleCompleted(done).setIsInNumerator(done).setIsInDenominator(true)
                    .setT0Iso8601(bundle.getT0Iso8601())
                    .setH1Completed(
                        SepsisAndSepticShockBundleService.isSepticShockH1Completed(bundle))
                    .setH3Completed(
                        SepsisAndSepticShockBundleService.isSepticShockH3Completed(bundle))
                    .setH6Completed(
                        SepsisAndSepticShockBundleService.isSepticShockH6Completed(bundle))
                    .build();
            series.total().bundles().add(row);
            if (month != null) month.bundles().add(row);
        }
    }

    private static List<Long> ids(List<PatientRecord> patients) {
        return patients.stream().map(PatientRecord::getId).distinct().toList();
    }

    private Report error(StatusCode code) {
        return new Report(ReturnCodeUtils.getReturnCode(messages, code),
            IcuQcConfigPB.getDefaultInstance(), Map.of(), Map.of());
    }

    private Report error(String message) {
        ReturnCode rt = ReturnCodeUtils.getReturnCode(
            messages, StatusCode.INTERNAL_EXCEPTION, message);
        return new Report(rt, IcuQcConfigPB.getDefaultInstance(), Map.of(), Map.of());
    }

    private record Report(ReturnCode rt, IcuQcConfigPB config, Map<QcMetric, QcSeries> results,
        Map<QcMetric, String> errors) {}

    private final String zone;
    private final List<String> messages;
    private final IcuQcConfigService settings;
    private final PatientService patientService;
    private final PatientReader reader;
    private final SepsisAndSepticShockBundleService bundles;
    private final BedUtilizationCalc beds;
    private final DepartmentRepository departments;
    private final StaffBedCalc staff;
    private final DoctorScoreQcReader doctorScores;
    private final PatientScoreRepository nursingScores;
    private final ReadmissionCalc readmissions;
    private final PathogenCalc pathogen;
}
