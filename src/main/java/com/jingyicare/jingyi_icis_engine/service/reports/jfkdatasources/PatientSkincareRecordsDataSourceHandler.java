package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincarePlan;
import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincarePlanAttr;
import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincareRecordAttr;
import com.jingyicare.jingyi_icis_engine.entity.skincares.SkincareType;
import com.jingyicare.jingyi_icis_engine.entity.skincares.SkincareTypeAttribute;
import com.jingyicare.jingyi_icis_engine.entity.users.Account;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkFieldDataPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincarePlanPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincareRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincarePlanAttrRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincarePlanRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareRecordAttrRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareTypeAttributeRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataSourceIds;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.common.JfkPdfUtils;
import com.jingyicare.jingyi_icis_engine.service.reports.common.PdfFontSet;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

@Component
@Slf4j
public class PatientSkincareRecordsDataSourceHandler extends AbstractJfkDataSourceHandler
    implements JfkDataSourceHandler.WithSnapshot {
    public PatientSkincareRecordsDataSourceHandler(
        JfkDataSourceSupport support,
        PatientSkincareRecordRepository skincareRecordRepo,
        PatientSkincarePlanRepository skincarePlanRepo,
        PatientSkincarePlanAttrRepository skincarePlanAttrRepo,
        PatientSkincareRecordAttrRepository skincareRecordAttrRepo,
        SkincareTypeRepository skincareTypeRepo,
        SkincareTypeAttributeRepository skincareTypeAttrRepo,
        JfkSignatureValueResolver signatureResolver,
        ReportProperties reportProperties,
        ResourceLoader resourceLoader
    ) {
        super(support);
        this.skincareRecordRepo = skincareRecordRepo;
        this.skincarePlanRepo = skincarePlanRepo;
        this.skincarePlanAttrRepo = skincarePlanAttrRepo;
        this.skincareRecordAttrRepo = skincareRecordAttrRepo;
        this.skincareTypeRepo = skincareTypeRepo;
        this.skincareTypeAttrRepo = skincareTypeAttrRepo;
        this.signatureResolver = signatureResolver;
        this.reportProperties = reportProperties;
        this.resourceLoader = resourceLoader;
    }

    @Override
    public String getMetaId() {
        return JfkDataSourceIds.PATIENT_SKINCARE_RECORDS;
    }

    @Override
    public Pair<ReturnCode, JfkDataSourcePB> handle(JfkDataSourcePB input) {
        return handleWithSnapshot(input, null, false);
    }

    @Override
    public Pair<ReturnCode, JfkDataSourcePB> handleWithSnapshot(
        JfkDataSourcePB input, CompactReportDay day, boolean groupLockHeld
    ) {
        Long pid = getInt64Input(input, FIELD_PID);
        String requestDeptId = getDeptIdInput(input, FIELD_DEPT_ID);
        String queryStartIso = getStringInput(input, FIELD_QUERY_START);
        String tableId = getStringInput(input, FIELD_TABLE_ID);
        List<Double> colWidths = getDoubleArrayInput(input, FIELD_COL_WIDTHS);
        double fontSize = getDoubleInput(input, FIELD_FONT_SIZE, DEFAULT_FONT_SIZE);
        double charSpacing = getDoubleInput(input, FIELD_CHAR_SPACING, 0d);
        double hPadding = getDoubleInput(input, FIELD_H_PADDING, 0d);

        List<String> missingFields = new ArrayList<>();
        if (pid == null || pid <= 0) missingFields.add(FIELD_PID);
        if (StrUtils.isBlank(queryStartIso)) missingFields.add(FIELD_QUERY_START);
        if (StrUtils.isBlank(tableId)) missingFields.add(FIELD_TABLE_ID);
        if (!missingFields.isEmpty()) {
            return error(StatusCode.JFK_MISSING_REQUIRED_FIELD, joinMissingFields(missingFields));
        }

        Pair<ReturnCode, JfkDataSourceSupport.PatientDayContext> windowResult = support
            .resolvePatientDayContext(pid, queryStartIso);
        if (windowResult.getFirst().getCode() != StatusCode.OK.ordinal()) {
            return new Pair<>(windowResult.getFirst(), null);
        }

        StatsDayWindow window = windowResult.getSecond().dayWindow();
        String deptId = windowResult.getSecond().patient().getDeptId();
        if (!StrUtils.isBlank(requestDeptId) && !requestDeptId.equals(deptId)) {
            log.warn(
                "Compact skincare records dept_id mismatch, pid={}, requestDeptId={}, patientDeptId={}",
                pid, requestDeptId, deptId
            );
        }

        JfkDataSourcePB.Builder outputBuilder = newOutputBuilder(input);
        PatientSnapshotPB snapshot = day == null ? null : day.snapshot(pid, deptId, window);
        List<CareRecord> records = snapshot == null
            ? skincareRecordRepo.findReportSkincareRecords(pid, window.monitoringStartUtc(),
                window.monitoringEndUtc()).stream()
                .map(row -> new CareRecord(row.getId(), row.getPid(),
                    row.getPatientSkincarePlanId(), row.getCreatedAt(), row.getModifiedBy()))
                .toList()
            : snapshot.getSkincareRecordsList().stream()
                .map(row -> new CareRecord(row.getId(), row.getPid(),
                    row.getPatientSkincarePlanId(),
                    TimeUtils.fromIso8601String(row.getCreatedAtIso8601(), "UTC"),
                    row.getModifiedBy())).toList();
        if (records.isEmpty()) {
            addEmptyOutputs(outputBuilder);
            return new Pair<>(returnCode(StatusCode.OK), outputBuilder.build());
        }

        SkincareData data = loadSkincareData(records, snapshot);
        Set<String> attrCodeWhitelist = attrCodeWhitelist();
        SkincareRows rows;
        try (PDDocument document = new PDDocument()) {
            PdfFontSet font = loadFont(document);
            rows = buildRows(
                records, data, attrCodeWhitelist, colWidths, font, fontSize, charSpacing, hPadding);
        } catch (IOException e) {
            log.error("Failed to wrap compact patient skincare records text: {}", e.getMessage(), e);
            return error(StatusCode.INTERNAL_EXCEPTION, e.getMessage());
        }

        addOutput(outputBuilder, FIELD_RECORD_TIME, rows.recordTime());
        addOutput(outputBuilder, FIELD_CONTENT, rows.content());
        addOutput(outputBuilder, FIELD_RECORDED_BY, rows.recordedBy());
        return new Pair<>(returnCode(StatusCode.OK), outputBuilder.build());
    }

    private SkincareRows buildRows(
        List<CareRecord> records,
        SkincareData data,
        Set<String> attrCodeWhitelist,
        List<Double> colWidths,
        PdfFontSet font,
        double fontSize,
        double charSpacing,
        double hPadding
    ) throws IOException {
        SkincareRows rows = new SkincareRows();
        for (CareRecord record : records.stream()
            .sorted(Comparator
                .comparing(CareRecord::createdAt, Comparator.nullsLast(LocalDateTime::compareTo))
                .thenComparing(CareRecord::id, Comparator.nullsLast(Long::compareTo)))
            .toList()) {
            Integer typeId = data.planTypes().get(record.planId());
            if (typeId == null) {
                log.warn(
                    "Compact skincare plan not found, pid={}, recordId={}, planId={}",
                    record.pid(), record.id(), record.planId()
                );
                continue;
            }
            SkincareType type = data.typeById().get(typeId);
            if (type == null) {
                log.warn(
                    "Compact skincare type not found, pid={}, recordId={}, planId={}, skincareTypeId={}",
                    record.pid(), record.id(), record.planId(), typeId
                );
                continue;
            }

            String planAttrsText = attrsText(
                data.planAttrsByPlanId().getOrDefault(record.planId(), List.of()),
                data.attrById(), attrCodeWhitelist, "plan", record.id());
            String recordAttrsText = attrsText(
                data.recordAttrsByRecordId().getOrDefault(record.id(), List.of()),
                data.attrById(), attrCodeWhitelist, "record", record.id());
            String content = content(type.getName(), planAttrsText, recordAttrsText);

            rows.add(
                stringsVal(wrap(formatLocal(record.createdAt()), RECORD_TIME_COL_INDEX, colWidths,
                    font, fontSize, charSpacing, hPadding)),
                stringsVal(wrap(content, CONTENT_COL_INDEX, colWidths, font, fontSize,
                    charSpacing, hPadding)),
                strVal(signatureResolver.resolve(record.modifiedBy(), data.accounts())
                    .displayValue())
            );
        }
        return rows;
    }

    private SkincareData loadSkincareData(List<CareRecord> records, PatientSnapshotPB snapshot) {
        Set<Long> planIds = records.stream().map(CareRecord::planId)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        Map<Long, Integer> planTypes = new LinkedHashMap<>();
        Map<Long, List<SkincareAttrValue>> planAttrs = new LinkedHashMap<>();
        Map<Long, List<SkincareAttrValue>> recordAttrs = new LinkedHashMap<>();
        if (snapshot == null) {
            List<Long> ids = List.copyOf(planIds);
            for (PatientSkincarePlan plan : skincarePlanRepo.findByIdInAndIsDeletedFalse(ids)) {
                planTypes.put(plan.getId(), plan.getSkincareTypeId());
            }
            for (PatientSkincarePlanAttr attr :
                skincarePlanAttrRepo.findByPatientSkincarePlanIdInAndIsDeletedFalse(ids)) {
                planAttrs.computeIfAbsent(attr.getPatientSkincarePlanId(), k -> new ArrayList<>())
                    .add(new SkincareAttrValue(attr.getSkincareAttrId(),
                        ProtoUtils.decodeGenericValue(attr.getValue()), attr.getId()));
            }
            List<Long> recordIds = records.stream().map(CareRecord::id).distinct().toList();
            for (PatientSkincareRecordAttr attr : skincareRecordAttrRepo
                .findByPatientSkincareRecordIdInAndIsDeletedFalse(recordIds)) {
                recordAttrs.computeIfAbsent(attr.getPatientSkincareRecordId(),
                    k -> new ArrayList<>()).add(new SkincareAttrValue(attr.getSkincareAttrId(),
                        ProtoUtils.decodeGenericValue(attr.getValue()), attr.getId()));
            }
        } else {
            // 兼容计划有效期外的历史维护，使用其引用的补充计划。
            Stream<PatientSkincarePlanPB> plans = Stream.concat(
                snapshot.getSkincarePlansList().stream(),
                snapshot.getSkincareRecordPlansList().stream());
            plans.filter(plan -> planIds.contains(plan.getId())).forEach(plan -> {
                planTypes.put(plan.getId(), plan.getSkincareTypeId());
                planAttrs.put(plan.getId(), plan.getAttrList().stream()
                    .map(attr -> new SkincareAttrValue(attr.getSkincareAttrId(),
                        attr.getValue(), attr.getId())).toList());
            });
            for (PatientSkincareRecordPB row : snapshot.getSkincareRecordsList()) {
                recordAttrs.put(row.getId(), row.getAttrList().stream()
                    .map(attr -> new SkincareAttrValue(attr.getSkincareAttrId(),
                        attr.getValue(), attr.getId())).toList());
            }
        }

        // 类型、属性配置和签名保持实时读取。
        List<Integer> typeIds = planTypes.values().stream().distinct().toList();
        Map<Integer, SkincareType> typeById = typeIds.isEmpty() ? Map.of()
            : skincareTypeRepo.findByIdInAndIsDeletedFalse(typeIds).stream()
                .collect(Collectors.toMap(SkincareType::getId, type -> type));
        List<Integer> attrIds = Stream.concat(planAttrs.values().stream(),
            recordAttrs.values().stream()).flatMap(List::stream)
            .map(SkincareAttrValue::attrId).distinct().toList();
        Map<Integer, SkincareTypeAttribute> attrById = attrIds.isEmpty() ? Map.of()
            : skincareTypeAttrRepo.findByIdInAndIsDeletedFalse(attrIds).stream()
                .collect(Collectors.toMap(SkincareTypeAttribute::getId, attr -> attr));
        List<String> signers = records.stream().map(CareRecord::modifiedBy)
            .filter(id -> !StrUtils.isBlank(id)).toList();
        return new SkincareData(planTypes, typeById, planAttrs, recordAttrs, attrById,
            signatureResolver.loadAccounts(signers));
    }

    private String attrsText(
        List<SkincareAttrValue> rawAttrs,
        Map<Integer, SkincareTypeAttribute> attrById,
        Set<String> attrCodeWhitelist,
        String sourceKind,
        Long recordId
    ) {
        List<SkincareAttrValue> values = rawAttrs.stream()
            .sorted(attrValueComparator(attrById))
            .toList();

        List<String> texts = new ArrayList<>();
        for (SkincareAttrValue value : values) {
            SkincareTypeAttribute attr = attrById.get(value.attrId());
            if (attr == null) {
                log.warn(
                    "Compact skincare attribute not found, sourceKind={}, recordId={}, attrId={}",
                    sourceKind, recordId, value.attrId()
                );
                continue;
            }
            if (!attrCodeWhitelist.isEmpty() && !attrCodeWhitelist.contains(safe(attr.getAttrCode()))) {
                continue;
            }
            String formattedValue = formatAttrValue(value, attr, sourceKind, recordId);
            if (StrUtils.isBlank(formattedValue)) {
                continue;
            }
            texts.add(safe(attr.getAttrName()) + ": " + formattedValue);
        }
        return String.join(", ", texts);
    }

    private Comparator<SkincareAttrValue> attrValueComparator(Map<Integer, SkincareTypeAttribute> attrById) {
        return Comparator
            .comparingInt((SkincareAttrValue value) -> {
                SkincareTypeAttribute attr = attrById.get(value.attrId());
                return attr == null || attr.getDisplayOrder() == null ? Integer.MAX_VALUE : attr.getDisplayOrder();
            })
            .thenComparingInt(value -> {
                SkincareTypeAttribute attr = attrById.get(value.attrId());
                return attr == null || attr.getId() == null ? Integer.MAX_VALUE : attr.getId();
            })
            .thenComparing(SkincareAttrValue::sourceId, Comparator.nullsLast(Long::compareTo));
    }

    private String formatAttrValue(
        SkincareAttrValue value,
        SkincareTypeAttribute attr,
        String sourceKind,
        Long recordId
    ) {
        GenericValuePB genericValue = value.value();
        if (genericValue == null) {
            log.warn(
                "Compact skincare attribute value decode failed, sourceKind={}, recordId={}, attrId={}, sourceId={}",
                sourceKind, recordId, value.attrId(), value.sourceId()
            );
            return "";
        }
        ValueMetaPB valueMeta = ProtoUtils.decodeValueMeta(attr.getAttrTypePb());
        if (valueMeta == null) {
            log.warn(
                "Compact skincare attribute value meta decode failed, sourceKind={}, recordId={}, attrId={}",
                sourceKind, recordId, value.attrId()
            );
            return "";
        }
        return ValueMetaUtils.extractAndFormatParamValue(genericValue, valueMeta);
    }

    private String content(String typeName, String planAttrsText, String recordAttrsText) {
        StringBuilder builder = new StringBuilder();
        if (!StrUtils.isBlank(typeName)) {
            builder.append(typeName);
        }
        if (!StrUtils.isBlank(planAttrsText)) {
            if (!builder.isEmpty()) builder.append(" ");
            builder.append(planAttrsText);
        }
        if (!StrUtils.isBlank(recordAttrsText)) {
            if (!builder.isEmpty()) builder.append("; ");
            builder.append(recordAttrsText);
        }
        return builder.toString();
    }

    private Set<String> attrCodeWhitelist() {
        if (reportProperties == null
            || reportProperties.getCompact() == null
            || reportProperties.getCompact().getSkincare() == null
            || StrUtils.isBlank(reportProperties.getCompact().getSkincare().getAttrCodeWhitelist())) {
            return Set.of();
        }
        return java.util.Arrays.stream(reportProperties.getCompact().getSkincare().getAttrCodeWhitelist().split(","))
            .map(String::trim)
            .filter(value -> !StrUtils.isBlank(value))
            .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private String formatLocal(LocalDateTime utcTime) {
        if (utcTime == null) return "";
        LocalDateTime localTime = TimeUtils.getLocalDateTimeFromUtc(utcTime, support.getZoneId());
        return DATE_TIME_FORMATTER.format(localTime);
    }

    private List<String> wrap(
        String value,
        int colIndex,
        List<Double> colWidths,
        PdfFontSet font,
        double fontSize,
        double charSpacing,
        double hPadding
    ) throws IOException {
        if (font == null || colIndex < 0 || colIndex >= colWidths.size()) {
            return List.of(value == null ? "" : value);
        }
        float availableWidth = (float) Math.max(0d, colWidths.get(colIndex) - 2d * Math.max(0d, hPadding));
        return JfkPdfUtils.getWrappedLines(
            font, (float) fontSize, availableWidth, (float) charSpacing,
            List.of(value == null ? "" : value));
    }

    private PdfFontSet loadFont(PDDocument document) throws IOException {
        Resource fontResource = resourceLoader.getResource(reportProperties.getCompact().getFont());
        return PdfFontSet.load(document, fontResource);
    }

    private void addEmptyOutputs(JfkDataSourcePB.Builder outputBuilder) {
        addOutput(outputBuilder, FIELD_RECORD_TIME, List.of());
        addOutput(outputBuilder, FIELD_CONTENT, List.of());
        addOutput(outputBuilder, FIELD_RECORDED_BY, List.of());
    }

    private void addOutput(JfkDataSourcePB.Builder outputBuilder, String id, List<JfkValPB> vals) {
        outputBuilder.addOutputData(JfkFieldDataPB.newBuilder()
            .setId(id)
            .addAllVals(vals)
            .build());
    }

    private JfkValPB stringsVal(List<String> lines) {
        return JfkValPB.newBuilder()
            .addAllStrsVal(lines == null || lines.isEmpty() ? List.of("") : lines)
            .build();
    }

    private JfkValPB strVal(String value) {
        return JfkValPB.newBuilder()
            .setStrVal(safe(value))
            .build();
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    private List<Double> getDoubleArrayInput(JfkDataSourcePB input, String fieldId) {
        JfkFieldDataPB fieldData = getInputField(input, fieldId);
        if (fieldData == null) return List.of();
        if (fieldData.getValsCount() == 0 && fieldData.hasVal()) {
            return List.of(fieldData.getVal().getDoubleVal());
        }
        return fieldData.getValsList().stream()
            .map(JfkValPB::getDoubleVal)
            .toList();
    }

    private double getDoubleInput(JfkDataSourcePB input, String fieldId, double fallback) {
        JfkFieldDataPB fieldData = getInputField(input, fieldId);
        return fieldData == null || !fieldData.hasVal() ? fallback : fieldData.getVal().getDoubleVal();
    }

    private JfkFieldDataPB getInputField(JfkDataSourcePB input, String fieldId) {
        for (JfkFieldDataPB fieldData : input.getInputDataList()) {
            if (fieldId.equals(fieldData.getId())) {
                return fieldData;
            }
        }
        return null;
    }

    private record CareRecord(
        Long id, Long pid, Long planId, LocalDateTime createdAt, String modifiedBy
    ) {}

    private record SkincareAttrValue(Integer attrId, GenericValuePB value, Long sourceId) {}

    private record SkincareData(
        Map<Long, Integer> planTypes,
        Map<Integer, SkincareType> typeById,
        Map<Long, List<SkincareAttrValue>> planAttrsByPlanId,
        Map<Long, List<SkincareAttrValue>> recordAttrsByRecordId,
        Map<Integer, SkincareTypeAttribute> attrById,
        Map<Long, Account> accounts
    ) {
    }

    private record SkincareRows(
        List<JfkValPB> recordTime,
        List<JfkValPB> content,
        List<JfkValPB> recordedBy
    ) {
        private SkincareRows() {
            this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }

        private void add(JfkValPB recordTimeVal, JfkValPB contentVal, JfkValPB recordedByVal) {
            recordTime.add(recordTimeVal);
            content.add(contentVal);
            recordedBy.add(recordedByVal);
        }
    }

    private static final String FIELD_PID = "pid";
    private static final String FIELD_DEPT_ID = "dept_id";
    private static final String FIELD_QUERY_START = "query_start";
    private static final String FIELD_TABLE_ID = "table_id";
    private static final String FIELD_COL_WIDTHS = "col_widths";
    private static final String FIELD_FONT_SIZE = "font_size";
    private static final String FIELD_CHAR_SPACING = "char_spacing";
    private static final String FIELD_H_PADDING = "h_padding";
    private static final String FIELD_RECORD_TIME = "record_time";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_RECORDED_BY = "recorded_by";
    private static final int RECORD_TIME_COL_INDEX = 0;
    private static final int CONTENT_COL_INDEX = 1;
    private static final int RECORDED_BY_COL_INDEX = 2;
    private static final double DEFAULT_FONT_SIZE = 8d;
    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final PatientSkincareRecordRepository skincareRecordRepo;
    private final PatientSkincarePlanRepository skincarePlanRepo;
    private final PatientSkincarePlanAttrRepository skincarePlanAttrRepo;
    private final PatientSkincareRecordAttrRepository skincareRecordAttrRepo;
    private final SkincareTypeRepository skincareTypeRepo;
    private final SkincareTypeAttributeRepository skincareTypeAttrRepo;
    private final JfkSignatureValueResolver signatureResolver;
    private final ReportProperties reportProperties;
    private final ResourceLoader resourceLoader;
}
