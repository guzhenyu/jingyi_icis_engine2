package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.Account;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkFieldDataPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.users.AccountRepository;
import com.jingyicare.jingyi_icis_engine.service.ca.CaSignatureImageService;
import com.jingyicare.jingyi_icis_engine.service.nursingrecords.NursingRecordReader;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataSourceIds;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

public class PatientNursingRecordsDataSourceHandlerTests {
    @Test
    public void handleReturnsOnlyNursingRecordRows() {
        TestContext ctx = new TestContext();
        NursingRecordPB nursingRecord = NursingRecordPB.newBuilder()
            .setId(10L)
            .setPatientId(10001L)
            .setEffectiveTimeIso8601("2026-04-17T00:10Z")
            .setContent("护理第一行 PaO₂\n护理第二行")
            .setCreatedBy("101")
            .setCreatedByAccountName("张护士")
            .setReviewedBy("102")
            .setReviewedByAccountName("李护士")
            .build();
        when(ctx.nursingRecordReader.getRecords(10001L, MON_START_UTC, MON_END_UTC))
            .thenReturn(List.of(nursingRecord));
        when(ctx.accountRepo.findByIdInAndIsDeletedFalse(any())).thenReturn(List.of(
            account(101L, "张护士", SIGNATURE_PNG),
            account(102L, "李护士", SIGNATURE_PNG)
        ));

        Pair<ReturnCode, JfkDataSourcePB> result = ctx.handler().handle(input());

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK.ordinal());
        Map<String, List<List<String>>> output = toOutputMap(result.getSecond());
        assertThat(output.get("record_time")).containsExactly(List.of("2026-04-17 08:10"));
        assertThat(output.get("content")).containsExactly(List.of("护理第一行 PaO₂", "护理第二行"));
        assertThat(output.get("recorded_by")).containsExactly(List.of(SIGNATURE_PNG));
        assertThat(output.get("reviewed_by")).containsExactly(List.of(SIGNATURE_PNG));

        verify(ctx.nursingRecordReader).getRecords(10001L, MON_START_UTC, MON_END_UTC);

        verifyNoInteractions(ctx.ca);
        when(ctx.ca.getPng(101L)).thenReturn(caPngResult());
        when(ctx.ca.getPng(102L)).thenReturn(new Pair<>(false, new byte[0]));
        Pair<ReturnCode, JfkDataSourcePB> compactResult = ctx.signatures.withCompactSignatures(
            () -> ctx.handler().handle(input()));
        Map<String, List<List<String>>> compact = toOutputMap(compactResult.getSecond());
        assertThat(compact.get("recorded_by")).containsExactly(List.of(CA_PNG));
        assertThat(compact.get("reviewed_by")).containsExactly(List.of(SIGNATURE_PNG));
        verify(ctx.ca).getPng(101L);
        verify(ctx.ca).getPng(102L);
    }

    @Test
    public void missingReviewerSkipsLookupAndCreatorFallsBackToRecordedName() {
        TestContext ctx = new TestContext();
        NursingRecordPB record = NursingRecordPB.newBuilder().setId(11L)
            .setEffectiveTimeIso8601("2026-04-17T07:00+08:00")
            .setCreatedBy("55").setCreatedByAccountName("记录人").setContent("护理记录").build();
        when(ctx.nursingRecordReader.getRecords(10001L, MON_START_UTC, MON_END_UTC))
            .thenReturn(List.of(record));
        when(ctx.accountRepo.findByIdInAndIsDeletedFalse(any()))
            .thenReturn(List.of(account(55L, "账号姓名", null)));

        when(ctx.ca.getPng(55L)).thenReturn(new Pair<>(false, new byte[0]));
        Pair<ReturnCode, JfkDataSourcePB> result = ctx.signatures.withCompactSignatures(
            () -> ctx.handler().handle(input()));
        Map<String, List<List<String>>> output = toOutputMap(result.getSecond());
        verify(ctx.ca).getPng(55L);
        verifyNoMoreInteractions(ctx.ca);
        assertThat(output.get("recorded_by")).containsExactly(List.of("记录人"));
        assertThat(output.get("reviewed_by")).containsExactly(List.of(""));
    }

    @Test
    void snapshotKeepsSourceOrderWithinMinuteAndBothSignaturesWithoutQueryingRecords() {
        TestContext ctx = new TestContext();
        NursingRecordPB first = NursingRecordPB.newBuilder().setId(12L)
            .setPatientId(10001L).setEffectiveTimeIso8601("2026-04-17T08:10+08:00")
            .setContent("首行\r\n次行").setCreatedBy("101").setCreatedByAccountName("记录人")
            .setReviewedBy("102").setReviewedByAccountName("审核人").build();
        // 第一条记录 ID 较大，但实际时间更早，快照仅保留到分钟。
        NursingRecordPB second = first.toBuilder().setId(10L).setContent("稍后")
            .clearReviewedBy().clearReviewedByAccountName().build();
        CompactReportDay day = day(PatientSnapshotPB.newBuilder()
            .addNursingRecords(first).addNursingRecords(second).build());
        when(ctx.ca.getPng(101L)).thenReturn(caPngResult());
        when(ctx.ca.getPng(102L)).thenReturn(new Pair<>(false, new byte[0]));

        Pair<ReturnCode, JfkDataSourcePB> result = ctx.signatures.withCompactSignatures(
            () -> ctx.handler().handleWithSnapshot(input(), day, true));

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        Map<String, List<List<String>>> output = toOutputMap(result.getSecond());
        assertThat(output.get("record_time")).containsExactly(
            List.of("2026-04-17 08:10"), List.of("2026-04-17 08:10"));
        assertThat(output.get("content")).containsExactly(List.of("首行", "次行"), List.of("稍后"));
        assertThat(output.get("recorded_by")).containsExactly(List.of(CA_PNG), List.of(CA_PNG));
        assertThat(output.get("reviewed_by")).containsExactly(List.of("审核人"), List.of(""));
        verifyNoInteractions(ctx.nursingRecordReader);
        verify(ctx.ca).getPng(101L);
    }

    @Test
    public void handleReturnsEmptyRowsWhenNoRecordsExist() {
        TestContext ctx = new TestContext();

        Pair<ReturnCode, JfkDataSourcePB> result = ctx.handler().handle(input());

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK.ordinal());
        Map<String, List<List<String>>> output = toOutputMap(result.getSecond());
        assertThat(output.get("record_time")).isEmpty();
        assertThat(output.get("content")).isEmpty();
        assertThat(output.get("recorded_by")).isEmpty();
        assertThat(output.get("reviewed_by")).isEmpty();
        CompactReportDay day = day(PatientSnapshotPB.getDefaultInstance());
        assertThat(ctx.handler().handleWithSnapshot(input(), day, false).getSecond())
            .isEqualTo(result.getSecond());
        verify(ctx.nursingRecordReader).getRecords(10001L, MON_START_UTC, MON_END_UTC);
        verifyNoInteractions(ctx.accountRepo, ctx.ca);
    }

    private static CompactReportDay day(PatientSnapshotPB snapshot) {
        return new CompactReportDay(10001L, "patient-dept", WINDOW,
            new NursingReportReader.Day(List.of(snapshot), List.of(), null, List.of()));
    }

    static Pair<Boolean, byte[]> caPngResult() {
        String encoded = CA_PNG.substring(CA_PNG.indexOf(',') + 1);
        return new Pair<>(true, Base64.getDecoder().decode(encoded));
    }

    private static JfkDataSourcePB input() {
        return JfkDataSourcePB.newBuilder()
            .setId(JfkDataSourceIds.compactTableScoped(JfkDataSourceIds.PATIENT_NURSING_RECORDS, "table-256"))
            .setMetaId(JfkDataSourceIds.PATIENT_NURSING_RECORDS)
            .addInputData(int64Input("pid", 10001L))
            .addInputData(strInput("dept_id", "request-dept"))
            .addInputData(strInput("query_start", "2026-04-17T00:00Z"))
            .addInputData(strInput("query_end", "2026-04-18T00:00Z"))
            .addInputData(strInput("table_id", "table-256"))
            .addInputData(doubleArrayInput("col_widths", List.of(300d, 1000d, 300d, 300d)))
            .addInputData(doubleInput("font_size", 6d))
            .addInputData(doubleInput("char_spacing", 0d))
            .addInputData(doubleInput("h_padding", 2d))
            .build();
    }

    private static Account account(Long id, String name, String signPic) {
        Account account = new Account();
        account.setId(id);
        account.setAccountId("account-" + id);
        account.setName(name);
        account.setSignPic(signPic);
        account.setIsDeleted(false);
        return account;
    }

    private static JfkFieldDataPB strInput(String id, String value) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .setVal(JfkValPB.newBuilder().setStrVal(value).build())
            .build();
    }

    private static JfkFieldDataPB int64Input(String id, long value) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .setVal(JfkValPB.newBuilder().setInt64Val(value).build())
            .build();
    }

    private static JfkFieldDataPB doubleInput(String id, double value) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .setVal(JfkValPB.newBuilder().setDoubleVal(value).build())
            .build();
    }

    private static JfkFieldDataPB doubleArrayInput(String id, List<Double> values) {
        return JfkFieldDataPB.newBuilder()
            .setId(id)
            .addAllVals(values.stream()
                .map(value -> JfkValPB.newBuilder().setDoubleVal(value).build())
                .toList())
            .build();
    }

    private static Map<String, List<List<String>>> toOutputMap(JfkDataSourcePB output) {
        return output.getOutputDataList().stream()
            .collect(Collectors.toMap(
                JfkFieldDataPB::getId,
                field -> field.getValsList().stream()
                    .map(val -> val.getStrsValCount() > 0
                        ? List.copyOf(val.getStrsValList())
                        : List.of(val.getStrVal()))
                    .toList()
            ));
    }

    private static class TestContext {
        private TestContext() {
            PatientRecord patient = new PatientRecord();
            patient.setId(10001L);
            patient.setDeptId("patient-dept");
            when(support.getStatusMsgList()).thenReturn(Collections.nCopies(400, "status"));
            when(support.getZoneId()).thenReturn("Asia/Shanghai");
            when(support.newOutputBuilder(any(JfkDataSourcePB.class))).thenAnswer(invocation -> {
                JfkDataSourcePB input = invocation.getArgument(0);
                return JfkDataSourcePB.newBuilder()
                    .setId(input.getId())
                    .setMetaId(input.getMetaId())
                    .addAllInputData(input.getInputDataList());
            });
            when(support.resolvePatientDayContext(10001L, "2026-04-17T00:00Z"))
                .thenReturn(new Pair<>(
                    ReturnCode.newBuilder().setCode(StatusCode.OK.ordinal()).build(),
                    new JfkDataSourceSupport.PatientDayContext(patient, WINDOW)
                ));
        }

        private PatientNursingRecordsDataSourceHandler handler() {
            ReportProperties properties = new ReportProperties();
            properties.getCompact().setFont("classpath:/fonts/msyh.ttf");
            return new PatientNursingRecordsDataSourceHandler(
                support,
                nursingRecordReader,
                signatures,
                properties,
                new DefaultResourceLoader()
            );
        }

        private final JfkDataSourceSupport support = mock(JfkDataSourceSupport.class);
        private final NursingRecordReader nursingRecordReader = mock(NursingRecordReader.class);
        private final AccountRepository accountRepo = mock(AccountRepository.class);
        private final CaSignatureImageService ca = mock(CaSignatureImageService.class);
        private final JfkSignatureValueResolver signatures =
            new JfkSignatureValueResolver(accountRepo, ca);
    }

    private static final LocalDateTime MON_START_UTC = LocalDateTime.of(2026, 4, 16, 23, 0);
    private static final LocalDateTime MON_END_UTC = LocalDateTime.of(2026, 4, 17, 23, 0);
    private static final StatsDayWindow WINDOW = new StatsDayWindow(
        MON_START_UTC, MON_END_UTC, MON_START_UTC, MON_END_UTC, 7, 7, 12);
    static final String CA_PNG = "data:image/png;base64,"
        + "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAAAAADRSSBWAAAAC0lEQVR4nGNg+A8AAQIBAEK+vGg"
        + "AAAAASUVORK5CYII=";
    private static final String SIGNATURE_PNG =
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII=";
}
