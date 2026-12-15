package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DailyBalancePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.DailyBalanceReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class MonitoringRecordReaderTests extends TestsBase {
    @Test
    void scoreReadsAllSamplesInTimeOrderWithoutAnOuterTransaction() {
        LocalDateTime now = TimeUtils.getNowUtc();
        try {
            insertTemperature(START.plusSeconds(30), 37.5f, false);
            insertTemperature(START, 36.5f, false);
            insertTemperature(START.plusMinutes(1), 38, true);
            insertTemperature(now.plusHours(1), 39, false);
            Pair<ValueMetaPB, List<TimedGenericValuePB>> result = observations.fetchMonitoringItem(
                PID, DEPT, "temperature", START, now.plusDays(1));

            assertThat(result.getFirst().getUnit()).isEqualTo("℃");
            assertThat(result.getSecond()).extracting(TimedGenericValuePB::getValueStr)
                .containsExactly("36.5℃", "37.5℃");
        } finally {
            jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", PID);
        }
    }

    @Test
    @Transactional
    void balanceLoadsBothLayoutsOnceAndPreservesFullTimeAcrossSnapshotConversion() {
        LocalDateTime time = START.plusSeconds(27).plusNanos(123456000);
        insertTemperature(time, 36.5f, false);
        insertTemperature(time.plusMinutes(1), 37.5f, true);
        insertTemperature(START.plusHours(1), 38, false);
        MonitoringParamPB code = MonitoringParamPB.newBuilder().setCode("in").build();
        MonitoringGroupBetaPB stats = MonitoringGroupBetaPB.newBuilder().addParam(code).build();
        MonitoringGroupBetaPB display = stats.toBuilder()
            .addParam(code.toBuilder().setCode("temperature")).build();
        PatientMonMetaService.BalanceGroups layout =
            new PatientMonMetaService.BalanceGroups(List.of(display), List.of(stats));
        RecordTimeRange range = new RecordTimeRange(START, START.plusHours(1));

        List<MonitoringRecordFact> result = readWithOneCodeQuery("patient_monitoring_records",
            () -> {
                assertThat(balances.read(PID, range, List.of())).isEmpty();
                return balances.read(PID, range, layout.recordCodes());
            });
        assertThat(observations.readGroups(PID, range, List.of(display))).singleElement()
            .satisfies(group -> {
                assertThat(group.getCodeRecords(0).getRecordValue(0).getValueStr()).isEmpty();
                assertThat(group.getCodeRecords(0).getRecordValue(0).getValue().getFloatVal())
                    .isEqualTo(36.5f);
            });
        assertThat(result).singleElement().satisfies(fact -> {
            assertThat(fact.recordId()).isPositive();
            assertThat(fact.effectiveTime()).isEqualTo(time);
            assertThat(fact.value().getValue().getFloatVal()).isEqualTo(36.5f);
            assertThat(fact.valueText()).isNull();
            assertThat(fact.unit()).isNull();
            assertThat(fact.source()).isEqualTo("manual");
            assertThat(MonMapper.toMonitoringRecordFact(MonMapper.toMonitoringRecordFactPB(fact)))
                .isEqualTo(fact);
        });
    }

    @Test
    @Transactional
    void overviewReadsBothDirectionsOnceAndKeepsDaysWithOnlyATarget() {
        LocalDateTime lastDay = START.plusDays(2);
        insertTotal(lastDay, MonEnums.DAILY_TOTAL_OUTPUT_CODE, 30, false);
        insertTotal(START, MonEnums.DAILY_TOTAL_INTAKE_CODE, 90, false);
        insertTotal(START, MonEnums.DAILY_TOTAL_OUTPUT_CODE, 20, false);
        insertTotal(lastDay, MonEnums.DAILY_TOTAL_INTAKE_CODE, 10, true);
        insertTotal(lastDay.plusMinutes(1), MonEnums.DAILY_TOTAL_OUTPUT_CODE, 50, false);
        insertTotal(START.plusDays(1), MonEnums.DAILY_TOTAL_BALANCE_CODE, 999, false);
        jdbc.update("""
            INSERT INTO patient_target_daily_balances
                (pid, shift_start_time, target_balance_ml, modified_at, is_deleted)
            VALUES (?, ?, 15, now(), false)
            """, PID, START.plusDays(1));

        Pair<StatusCode, List<DailyBalancePB>> result = readWithOneCodeQuery(
            "patient_monitoring_record_stats_daily",
            () -> daily.getDailyBalanceStats(PID, DEPT, START, lastDay));
        assertThat(result.getFirst()).isEqualTo(StatusCode.OK);
        assertThat(result.getSecond()).extracting(DailyBalancePB::getIntakeMl,
            DailyBalancePB::getOutputMl, DailyBalancePB::getBalanceStr,
            DailyBalancePB::getTargetBalanceMl)
            .containsExactly(tuple(90f, 20f, "70ml", 0f), tuple(0f, 0f, "0ml", 15f),
                tuple(0f, 30f, "-30ml", 0f));
    }

    private static <T> T readWithOneCodeQuery(String table, Supplier<T> read) {
        Logger logger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> sql = new ListAppender<>();
        sql.start();
        logger.addAppender(sql);
        logger.setLevel(Level.DEBUG);
        T result;
        try {
            result = read.get();
        } finally {
            logger.setLevel(previousLevel);
            logger.detachAppender(sql);
            sql.stop();
        }
        List<String> queries = sql.list.stream()
            .map(event -> event.getFormattedMessage().toLowerCase(Locale.ROOT))
            .filter(query -> query.contains(table)).toList();
        assertThat(queries).singleElement().satisfies(query ->
            assertThat(query).containsPattern("monitoring_param_code\\s+in\\s*\\(\\?,\\s*\\?\\)"));
        return result;
    }

    private void insertTemperature(LocalDateTime time, float celsius, boolean deleted) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(celsius)).build();
        jdbc.update("""
            INSERT INTO patient_monitoring_records
                (pid, dept_id, monitoring_param_code, effective_time, param_value, source,
                 modified_at, is_deleted)
            VALUES (?, ?, 'temperature', ?, ?, 'manual', now(), ?)
            """, PID, DEPT, time, ProtoUtils.encodeMonitoringValue(value), deleted);
    }

    private void insertTotal(LocalDateTime date, String code, float ml, boolean deleted) {
        GenericValuePB value = GenericValuePB.newBuilder().setFloatVal(ml).build();
        jdbc.update("""
            INSERT INTO patient_monitoring_record_stats_daily
                (pid, dept_id, monitoring_param_code, effective_time, param_value,
                 modified_at, is_deleted)
            VALUES (?, ?, ?, ?, ?, now(), ?)
            """, PID, DEPT, code, date, ProtoUtils.encodeGenericValue(value), deleted);
    }

    private static final Long PID = 9_620_882L;
    private static final String DEPT = "monitoring-readers";
    private static final LocalDateTime START = LocalDateTime.of(2025, 1, 1, 16, 0);
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObservationRecordReader observations;
    @Autowired private DailyBalanceReader daily;
    @Autowired private BalanceRecordReader balances;
}
