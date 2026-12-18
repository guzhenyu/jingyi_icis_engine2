package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.users.Account;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkFieldDataPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.orders.nursing.NursingOrderReader;
import com.jingyicare.jingyi_icis_engine.service.orders.nursing.NursingOrderReader.CompletedExecution;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataSourceIds;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.common.JfkPdfUtils;
import com.jingyicare.jingyi_icis_engine.service.reports.common.PdfFontSet;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@Slf4j
public class PatientNursingOrdersDataSourceHandler extends AbstractJfkDataSourceHandler
    implements JfkDataSourceHandler.WithSnapshot {
    public PatientNursingOrdersDataSourceHandler(
        JfkDataSourceSupport support,
        NursingOrderReader nursingOrderReader,
        JfkSignatureValueResolver signatureResolver,
        ReportProperties reportProperties,
        ResourceLoader resourceLoader
    ) {
        super(support);
        this.nursingOrderReader = nursingOrderReader;
        this.signatureResolver = signatureResolver;
        this.reportProperties = reportProperties;
        this.resourceLoader = resourceLoader;
    }

    @Override
    public String getMetaId() {
        return JfkDataSourceIds.PATIENT_NURSING_ORDERS;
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
                "Compact nursing orders dept_id mismatch, pid={}, requestDeptId={}, patientDeptId={}",
                pid, requestDeptId, deptId
            );
        }

        // 快照保留 readCompleted 按完成时间、执行 ID 排列的顺序。
        List<CompletedExecution> executionRecords = day == null
            ? nursingOrderReader.readCompleted(pid, window.monitoringStartUtc(),
                window.monitoringEndUtc())
            : day.snapshot(pid, deptId, window).getNursingOrderCompletionsList().stream()
                .map(row -> new CompletedExecution(
                    row.getExecutionId(), row.getNursingOrderId(), row.getNursingOrderName(),
                    TimeUtils.fromIso8601String(row.getPlanTimeIso8601(), "UTC"),
                    TimeUtils.fromIso8601String(row.getCompletedTimeIso8601(), "UTC"),
                    row.getCompletedBy(), row.getNote()))
                .toList();

        JfkDataSourcePB.Builder outputBuilder = newOutputBuilder(input);
        if (executionRecords.isEmpty()) {
            addEmptyOutputs(outputBuilder);
            return new Pair<>(returnCode(StatusCode.OK), outputBuilder.build());
        }

        Map<Long, Account> accounts = signatureResolver.loadAccounts(
            executionRecords.stream()
                .map(CompletedExecution::completedBy)
                .toList());

        NursingOrderRows rows;
        try (PDDocument document = new PDDocument()) {
            PdfFontSet font = loadFont(document);
            rows = buildRows(
                executionRecords,
                accounts,
                colWidths,
                font,
                fontSize,
                charSpacing,
                hPadding
            );
        } catch (IOException e) {
            log.error("Failed to wrap compact patient nursing orders text: {}", e.getMessage(), e);
            return error(StatusCode.INTERNAL_EXCEPTION, e.getMessage());
        }

        addOutput(outputBuilder, FIELD_RECORD_TIME, rows.recordTime());
        addOutput(outputBuilder, FIELD_CONTENT, rows.content());
        addOutput(outputBuilder, FIELD_RECORDED_BY, rows.recordedBy());
        return new Pair<>(returnCode(StatusCode.OK), outputBuilder.build());
    }

    private NursingOrderRows buildRows(
        List<CompletedExecution> executionRecords,
        Map<Long, Account> accounts,
        List<Double> colWidths,
        PdfFontSet font,
        double fontSize,
        double charSpacing,
        double hPadding
    ) throws IOException {
        NursingOrderRows rows = new NursingOrderRows();
        for (CompletedExecution record : executionRecords) {
            if (StrUtils.isBlank(record.orderName())) {
                log.warn(
                    "Nursing order name is empty for compact nursing orders, " +
                        "executionRecordId={}, nursingOrderId={}",
                    record.executionId(), record.nursingOrderId()
                );
            }
            rows.add(
                stringsVal(wrap(
                    formatLocal(record.completedTimeUtc()),
                    RECORD_TIME_COL_INDEX,
                    colWidths,
                    font,
                    fontSize,
                    charSpacing,
                    hPadding
                )),
                stringsVal(wrap(
                    nursingExecutionContent(record.orderName(), record.note()),
                    CONTENT_COL_INDEX,
                    colWidths,
                    font,
                    fontSize,
                    charSpacing,
                    hPadding
                )),
                strVal(signatureResolver.resolve(record.completedBy(), accounts).displayValue())
            );
        }
        return rows;
    }

    private String nursingExecutionContent(String orderName, String note) {
        String content = safe(orderName);
        if (StrUtils.isBlank(note)) {
            return content;
        }
        return content + "(备注: " + note + ")";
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
        // 护嘱名称和备注可能包含换行，先保留原文分行，再按列宽折行。
        List<String> lines = Arrays.asList(safe(value).split("\\R", -1));
        if (font == null || colIndex < 0 || colIndex >= colWidths.size()) {
            return lines;
        }
        float availableWidth = (float) Math.max(
            0d, colWidths.get(colIndex) - 2d * Math.max(0d, hPadding));
        return JfkPdfUtils.getWrappedLines(
            font, (float) fontSize, availableWidth, (float) charSpacing, lines
        );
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

    private record NursingOrderRows(
        List<JfkValPB> recordTime,
        List<JfkValPB> content,
        List<JfkValPB> recordedBy
    ) {
        private NursingOrderRows() {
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
    private static final double DEFAULT_FONT_SIZE = 8d;
    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final NursingOrderReader nursingOrderReader;
    private final JfkSignatureValueResolver signatureResolver;
    private final ReportProperties reportProperties;
    private final ResourceLoader resourceLoader;
}
