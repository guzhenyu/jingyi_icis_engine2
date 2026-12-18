package com.jingyicare.jingyi_icis_engine.service.bga.records;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Transactional
class BgaReaderTests extends TestsBase {
    @BeforeEach
    void prepare() {
        pid = jdbc.queryForObject("INSERT INTO patient_records (dept_id) VALUES (?) RETURNING id",
            Long.class, DEPT);
        for (String code : List.of(CODE, OTHER)) {
            jdbc.update("""
                INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
                VALUES (?, '血气测试项', ?, 0, 9999)
                """, code, ProtoUtils.encodeValueMeta(
                    ValueMetaTestUtils.newValueMetaFloat(1, false)));
        }
    }

    @Test
    void pageKeepsConflictsAndZeroesWithoutChangingTimestampsOrMissingRecorder() {
        long first = record(START, 1);
        long last = record(LAST, 1);
        record(START.plusMinutes(1), 1);
        detail(first, CODE, "", "0.00");
        detail(first, OTHER, "!", "错误编码");
        detail(last, CODE, VALUE, "07.400");

        List<PatientBgaRecord> records = reader.pageRecords(pid, START, LAST);
        GetPatientBgaRecordsResp response = oneBgaQuery("org.hibernate.SQL",
            () -> pageResponse(records), "patient_bga_record_details");
        List<PatientBgaRecordPB> page = response.getRecordList();

        assertThat(response.getReviewVersionMap()).containsOnlyKeys(first, last);
        assertThat(response.getReviewVersionOrThrow(first))
            .isNotEqualTo(response.getReviewVersionOrThrow(last));
        assertThat(page).extracting(PatientBgaRecordPB::getId).containsExactly(last, first);
        assertThat(page).allSatisfy(record -> {
            assertThat(record.hasEffectiveTimeUtcIso8601()).isFalse();
            assertThat(record.hasRecordedByAccountId()).isFalse();
            assertThat(record.hasReviewedByAccountId()).isFalse();
        });
        assertThat(page).extracting(PatientBgaRecordPB::getEffectiveTimeIso8601)
            .containsOnly(TimeUtils.toIso8601String(START, config.getZoneId()));
        assertThat(page.getFirst().getBgaResult(0).getValueStr()).isEqualTo("7.4");
        assertThat(page.getLast().getBgaResultList()).singleElement().satisfies(zero -> {
            assertThat(zero.hasValue()).isTrue();
            assertThat(zero.getValue().getFloatVal()).isZero();
            assertThat(zero.getValueStr()).isEqualTo("0");
        });
        assertNoBackfill(last);
    }

    @Test
    void wrongTypeAndNonFiniteHistoryAreNotShownOrScoredAsZero() {
        long wrong = record(START, 1);
        GenericValuePB text = GenericValuePB.newBuilder().setStrVal("7.43").build();
        detail(wrong, CODE, ProtoUtils.encodeGenericValue(text), "07.430");
        detail(wrong, OTHER, "", "0.0");
        detail(record(START.plusSeconds(5), 1), CODE, ProtoUtils.encodeGenericValue(
            GenericValuePB.newBuilder().setFloatVal(Float.NaN).build()), "NaN");
        detail(record(START.plusSeconds(10), 1), CODE, VALUE, "7.40");

        List<PatientBgaRecord> records = reader.pageRecords(pid, START, LAST);
        GetPatientBgaRecordsResp page = pageResponse(records);
        assertThat(page.getRecord(2).getBgaResultList()).singleElement().satisfies(zero -> {
            assertThat(zero.getParamCode()).isEqualTo(OTHER);
            assertThat(zero.getValueStr()).isEqualTo("0");
        });
        assertThat(page.getRecord(1).getBgaResultList()).isEmpty();
        assertThat(reader.fetchArterialBgaRecords(pid, DEPT, CODE, START, LAST).getSecond())
            .extracting(TimedGenericValuePB::getValueStr).containsExactly("7.40");

        // 原始事实仍可追溯，不把错类型的文本拆成浮点零写入快照。
        StatsDayWindow day = window(0, 1);
        BgaResultPB saved = reader.readSnapshots(pid, List.of(day))
            .get(day).getFirst().getBgaResult(0);
        assertThat(saved.getValueStr()).isEqualTo("07.430");
        assertThat(saved.getValue()).isEqualTo(text);
    }

    @Test
    void textDictionaryCanDisplayTextButCannotProduceANumericScore() {
        jdbc.update("INSERT INTO dept_monitoring_params (dept_id, code, type_pb) VALUES (?, ?, ?)",
            DEPT, CODE, ProtoUtils.encodeValueMeta(
                ValueMetaPB.newBuilder().setValueType(TypeEnumPB.STRING).build()));
        detail(record(START, 1), CODE, ProtoUtils.encodeGenericValue(
            GenericValuePB.newBuilder().setStrVal("待复查").build()), "待复查");
        assertThat(pageResponse(reader.pageRecords(pid, START, LAST)).getRecord(0)
            .getBgaResult(0).getValueStr()).isEqualTo("待复查");
        assertThat(reader.fetchArterialBgaRecords(pid, DEPT, CODE, START, LAST).getSecond())
            .isEmpty();
    }

    @Test
    void reviewVersionsMatchDatabaseAfterSameTransactionBackfillAndDetailUpdate() {
        long id = record(LAST, 1);
        long detailId = detail(id, CODE, VALUE, "7.400");
        PatientBgaRecord row = entityManager.find(PatientBgaRecord.class, id);
        PatientBgaRecordDetail detail = entityManager.find(PatientBgaRecordDetail.class, detailId);
        row.setRecordedBy("A");
        row.setRecordedAt(START.plusNanos(123_456_499));
        row.setModifiedAt(START.plusNanos(123_456_500));
        detail.setModifiedAt(START.plusNanos(999_999_500));
        GetPatientBgaRecordsResp first = pageResponse(List.of(row));
        entityManager.flush();
        entityManager.clear();

        List<PatientBgaRecord> reloaded = reader.pageRecords(pid, START, LAST);
        GetPatientBgaRecordsResp next = pageResponse(reloaded);
        assertThat(reloaded.getFirst().getRecordedAt()).isEqualTo(START.plusNanos(123_456_000));
        assertThat(reloaded.getFirst().getModifiedAt()).isEqualTo(START.plusNanos(123_457_000));
        assertThat(entityManager.find(PatientBgaRecordDetail.class, detailId).getModifiedAt())
            .isEqualTo(START.plusSeconds(1));
        assertThat(next.getReviewVersionMap()).containsOnlyKeys(id)
            .isEqualTo(first.getReviewVersionMap());

        // 同样显示为 7.4，单独修改原文也必须改变审核版本。
        jdbc.update("UPDATE patient_bga_record_details SET param_value_str = '7.40' WHERE id = ?",
            detailId);
        entityManager.clear();
        GetPatientBgaRecordsResp corrected = pageResponse(reader.pageRecords(pid, START, LAST));
        assertThat(corrected.getRecordList()).isEqualTo(next.getRecordList());
        assertThat(corrected.getReviewVersionOrThrow(id))
            .isNotEqualTo(next.getReviewVersionOrThrow(id));
    }

    @Test
    void emptyRecordHasVersionAndEmptyPageHasNone() {
        assertThat(pageResponse(List.of()).getReviewVersionMap()).isEmpty();
        long id = record(START, 1);
        List<PatientBgaRecord> rows = reader.pageRecords(pid, START, LAST);
        GetPatientBgaRecordsResp page = pageResponse(rows);
        assertThat(page.getReviewVersionOrThrow(id)).isEqualTo(
            BgaReviewVersion.of(rows.getFirst(), List.of()));
    }

    @Test
    void arterialScoreUsesExactHalfOpenWindowAndKeepsOriginalText() {
        LocalDateTime start = START.plusSeconds(1);
        detail(record(START, 1), CODE, VALUE, "早于起点");
        detail(record(LAST, 1), CODE, VALUE, "等于终点");
        detail(record(start, 2), CODE, VALUE, "静脉血");
        detail(record(start.plusSeconds(1), 1), CODE, "!", "坏值");
        detail(record(start.plusSeconds(2), 1), CODE, VALUE, "07.400");
        detail(record(start, 1), CODE, "", "0.00");
        softDeleteSamples();

        List<TimedGenericValuePB> values = oneJoinedQuery(() ->
            reader.fetchArterialBgaRecords(pid, DEPT, CODE, start, LAST).getSecond());

        assertThat(values).extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("0.00", "07.400");
        assertThat(values.getFirst().hasValue()).isTrue();
        assertThat(values.getFirst().getValue().getFloatVal()).isZero();
        assertThat(values).extracting(TimedGenericValuePB::getRecordedAtIso8601)
            .containsOnly(TimeUtils.toIso8601String(START, config.getZoneId()));
    }

    @Test
    void reportReadsSignaturesAndDetailsTogetherAndPreservesBothShiftBoundaries() {
        long first = record(START, 1);
        long middle = record(START.plusSeconds(13), 1);
        long last = record(LAST, 2);
        record(START.plusMinutes(1), 2);
        long a = detail(first, CODE, "", "0.00");
        long b = detail(first, OTHER, VALUE, "07.400");
        setSignatures(first);
        long empty = softDeleteSamples();

        StatsDayWindow firstWindow = new StatsDayWindow(START, LAST, START, LAST, 8, 8, 0);
        StatsDayWindow secondWindow = new StatsDayWindow(
            START.plusSeconds(13), LAST.plusNanos(1000), START, LAST, 8, 8, 0);
        Map<StatsDayWindow, List<PatientBgaRecordPB>> days = oneJoinedQuery(() ->
            reader.readSnapshots(pid, List.of(firstWindow, secondWindow)));
        List<PatientBgaRecordPB> result = days.get(firstWindow);
        assertThat(result).extracting(PatientBgaRecordPB::getId)
            .containsExactly(first, middle, empty);
        PatientBgaRecordPB signed = result.getFirst();
        assertThat(signed.getRecordedByAccountId()).isEqualTo("101");
        assertThat(signed.getReviewedByAccountId()).isEqualTo("102");
        assertThat(signed.getReviewedAtIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(LAST, "UTC"));
        assertThat(result).extracting(PatientBgaRecordPB::getBgaResultCount)
            .containsExactly(2, 0, 0);
        assertThat(signed.getBgaResultList()).extracting(BgaResultPB::getId).containsExactly(a, b);
        assertThat(signed.getBgaResultList()).extracting(BgaResultPB::getValueStr)
            .containsExactly("0.00", "07.400");
        List<PatientBgaRecordPB> inclusive = days.get(secondWindow);
        assertThat(inclusive).extracting(PatientBgaRecordPB::getId)
            .containsExactly(middle, empty, last);
        assertThat(inclusive.getLast().getEffectiveTimeUtcIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(LAST, "UTC"));
        assertNoBackfill(last);
    }

    @Test
    void snapshotsKeepConflictsRawValuesAndAuditPrecisionAcrossOverlapsAndGaps() {
        long first = record(START, 1);
        long last = record(LAST, 1);
        long next = record(START.plusMinutes(1), 1);
        record(START.plusMinutes(3), 1);
        long a = detail(first, CODE, VALUE, "07.400");
        long b = detail(first, OTHER, "", "0");
        detail(last, CODE, "!bad", "保留原文");
        setSignatures(first);
        long empty = softDeleteSamples();

        StatsDayWindow current = window(0, 1);
        StatsDayWindow overlap = window(0, 2);
        StatsDayWindow adjacent = window(1, 2);
        StatsDayWindow later = window(4, 6);
        Map<StatsDayWindow, List<PatientBgaRecordPB>> days = oneJoinedQuery(() ->
            reader.readSnapshots(pid, List.of(later, current, adjacent, overlap, current)));

        assertThat(days.get(later)).isEmpty();
        assertThat(days.get(current)).extracting(PatientBgaRecordPB::getId)
            .containsExactly(first, empty, last);
        assertThat(days.get(overlap)).extracting(PatientBgaRecordPB::getId)
            .containsExactly(first, empty, last, next);
        assertThat(days.get(adjacent)).extracting(PatientBgaRecordPB::getId).containsExactly(next);
        assertThat(days.get(current).get(1).getBgaResultCount()).isZero();

        PatientBgaRecordPB row = days.get(current).getFirst();
        assertThat(row.getRecordedBy()).isEqualTo("录入");
        assertThat(row.getReviewedBy()).isEqualTo("审核");
        String auditTime = TimeUtils.toIso8601StringWithNanos(LAST, "UTC");
        assertThat(row.getRecordedAtIso8601()).isEqualTo(auditTime);
        assertThat(row.getReviewedAtIso8601()).isEqualTo(auditTime);
        assertThat(row.getBgaResultList()).extracting(BgaResultPB::getId).containsExactly(a, b);
        assertThat(row.getBgaResult(0).getValueStr()).isEqualTo("07.400");
        assertThat(row.getBgaResult(1).hasValue()).isTrue();
        assertThat(row.getBgaResult(1).getValue().getFloatVal()).isZero();
        PatientBgaRecordPB damaged = days.get(current).getLast();
        assertThat(damaged.getEffectiveTimeIso8601()).isEqualTo("2026-11-05T08:30Z");
        assertThat(damaged.getBgaResult(0).hasValue()).isFalse();
        assertThat(damaged.getBgaResult(0).getValueStr()).isEqualTo("保留原文");
        assertNoBackfill(last);
    }

    private long softDeleteSamples() {
        long removed = record(START.plusSeconds(14), 1);
        detail(removed, CODE, VALUE, "主记录已删除");
        jdbc.update("UPDATE patient_bga_records SET is_deleted = TRUE WHERE id = ?", removed);
        long empty = record(START.plusSeconds(15), 1);
        long deleted = detail(empty, CODE, VALUE, "明细已删除");
        jdbc.update("UPDATE patient_bga_record_details SET is_deleted = TRUE WHERE id = ?",
            deleted);
        return empty;
    }

    private void setSignatures(long id) {
        jdbc.update("""
            UPDATE patient_bga_records SET recorded_by = '101', recorded_by_account_name = '录入',
                recorded_at = ?, reviewed_by = '102', reviewed_by_account_name = '审核',
                reviewed_at = ? WHERE id = ?
            """, LAST, LAST, id);
    }

    private void assertNoBackfill(long id) {
        entityManager.flush();
        assertThat(jdbc.queryForObject("""
            SELECT recorded_by IS NULL AND recorded_at IS NULL AND effective_time = ?
            FROM patient_bga_records WHERE id = ?
            """, Boolean.class, LAST, id)).isTrue();
    }

    private StatsDayWindow window(int start, int end) {
        return new StatsDayWindow(START.plusMinutes(start), START.plusMinutes(end),
            START.minusHours(1), START.plusHours(1), 7, 8, 0);
    }

    private long record(LocalDateTime time, int category) {
        return jdbc.queryForObject("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, modified_at,
                 from_monitoring, is_deleted)
            VALUES (?, ?, ?, ?, ?, FALSE, FALSE) RETURNING id
            """, Long.class, pid, DEPT, category, time, time);
    }

    private long detail(long recordId, String code, String value, String original) {
        return jdbc.queryForObject("""
            INSERT INTO patient_bga_record_details
                (record_id, monitoring_param_code, param_value, param_value_str,
                 modified_at, is_deleted)
            VALUES (?, ?, ?, ?, ?, FALSE) RETURNING id
            """, Long.class, recordId, code, value, original, START);
    }

    private GetPatientBgaRecordsResp pageResponse(List<PatientBgaRecord> rows) {
        GetPatientBgaRecordsResp.Builder response = GetPatientBgaRecordsResp.newBuilder();
        reader.fillPage(DEPT, rows, response);
        return response.build();
    }

    private static <T> T oneJoinedQuery(Supplier<T> read) {
        return oneBgaQuery(JdbcTemplate.class.getName(), read,
            "patient_bga_records", "patient_bga_record_details");
    }

    private static <T> T oneBgaQuery(String loggerName, Supplier<T> read, String... tables) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.DEBUG);
        try {
            T result = read.get();
            List<String> queries = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(sql -> sql.contains("patient_bga_records")
                    || sql.contains("patient_bga_record_details")).toList();
            assertThat(queries).singleElement().satisfies(sql -> assertThat(sql).contains(tables));
            return result;
        } finally {
            logger.setLevel(previous);
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private static final String DEPT = "bga-reader-tests";
    private static final String CODE = "bga-reader-code";
    private static final String OTHER = "bga-reader-other";
    private static final String VALUE = ProtoUtils.encodeGenericValue(
        GenericValuePB.newBuilder().setFloatVal(7.4f).build());
    private static final LocalDateTime START = LocalDateTime.of(2026, 11, 5, 8, 30);
    private static final LocalDateTime LAST = START.plusMinutes(1).minusNanos(1000);
    @Autowired private BgaReader reader;
    @Autowired private Config config;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    private long pid;
}
