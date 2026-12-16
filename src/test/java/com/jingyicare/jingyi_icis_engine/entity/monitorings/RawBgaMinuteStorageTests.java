package com.jingyicare.jingyi_icis_engine.entity.monitorings;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.repository.monitorings.RawBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

@Transactional
class RawBgaMinuteStorageTests extends TestsBase {
    @Test
    void originalSchemaReadsBothPreciseAndMinuteRowsWithoutChangingDeviceTime()
        throws IOException {
        jdbc.execute("CREATE SCHEMA raw_bga_minute_tests");
        jdbc.execute("SET LOCAL search_path TO raw_bga_minute_tests");
        String schema = new ClassPathResource("config/db/schema.postgresql.sql")
            .getContentAsString(StandardCharsets.UTF_8);
        jdbc.execute(schema.substring(schema.indexOf("CREATE TABLE raw_bga_records ("),
            schema.indexOf("CREATE TABLE raw_bga_record_details (")));

        assertThat(jdbc.queryForList("""
            SELECT column_name FROM information_schema.columns
            WHERE table_schema = current_schema() AND table_name = 'raw_bga_records'
            ORDER BY ordinal_position
            """, String.class)).containsExactly(
                "id", "mrn_bednum", "bga_category_id", "effective_time");
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM pg_trigger
            WHERE tgrelid = 'raw_bga_records'::regclass AND NOT tgisinternal
            """, Long.class)).isZero();

        LocalDateTime minute = LocalDateTime.of(2026, 12, 16, 8, 30);
        LocalDateTime boundary = minute.plusSeconds(20).plusNanos(1_000);
        LocalDateTime after = boundary.plusNanos(1_000);
        jdbc.update("""
            INSERT INTO raw_bga_records (mrn_bednum, bga_category_id, effective_time)
            VALUES ('7', 1, ?), ('7', 1, ?), ('7', 1, ?)
            """, minute, boundary, after);

        assertThat(records.findByEffectiveTimeBetween(minute, boundary))
            .extracting(RawBgaRecord::getEffectiveTime)
            .containsExactlyInAnyOrder(minute, boundary);
        assertThat(records.findByMrnBednumAndEffectiveTimeBetween("7", boundary, after))
            .extracting(RawBgaRecord::getEffectiveTime)
            .containsExactlyInAnyOrder(boundary, after);
    }

    @Autowired private RawBgaRecordRepository records;
    @Autowired private JdbcTemplate jdbc;
}
