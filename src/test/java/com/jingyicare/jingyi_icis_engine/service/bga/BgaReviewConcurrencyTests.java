package com.jingyicare.jingyi_icis_engine.service.bga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReviewPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaReviewConcurrencyTests extends TestsBase {
    private record Viewed(long pid, long id, String version) {}

    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        jdbc.update("""
            INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
            VALUES (?, '血气并发审核', ?, 0, 9999)
            """, CODE, ProtoUtils.encodeValueMeta(ValueMetaTestUtils.newValueMetaFloat(1, false)));
        first = view();
        second = view();
    }

    @AfterEach
    void cleanup() {
        pool.close();
        SecurityContextHolder.clearContext();
        for (Viewed row : new Viewed[] {first, second}) {
            if (row == null) continue;
            jdbc.update("DELETE FROM patient_bga_record_details WHERE record_id = ?", row.id());
            jdbc.update("DELETE FROM patient_bga_records WHERE id = ?", row.id());
            jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", row.pid());
            jdbc.update("DELETE FROM patient_records WHERE id = ?", row.pid());
            jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key = ?",
                LockKeys.patientSnapshot(row.pid()));
        }
        jdbc.update("DELETE FROM monitoring_params WHERE code = ?", CODE);
    }

    @Test
    void deletionWhileReviewWaitsNeverResurrectsTheRecord() throws Exception {
        int code = reviewAfterChange(() -> assertThat(writer.delete(second.id(), second.pid(),
            second.version(), new CurrentAccount("editor", "editor", "修改人")))
            .isEqualTo(StatusCode.OK));
        assertThat(code).isEqualTo(StatusCode.PATIENT_BGA_RECORD_NOT_FOUND_VALUE);
        assertThat(jdbc.queryForObject("""
            SELECT r.is_deleted AND d.is_deleted FROM patient_bga_records r
            JOIN patient_bga_record_details d ON d.record_id = r.id WHERE r.id = ?
            """, Boolean.class, second.id())).isTrue();
    }

    @Test
    void detailOnlyChangeWhileReviewWaitsRejectsBothPatients() throws Exception {
        int code = reviewAfterChange(() -> assertThat(jdbc.update("""
            UPDATE patient_bga_record_details SET param_value_str = '0.00' WHERE record_id = ?
            """, second.id())).isOne());
        assertThat(code).isEqualTo(StatusCode.BGA_REVIEW_VERSION_MISMATCH_VALUE);
    }

    @Test
    void oppositePatientOrdersFinishWithOnlyOneWinningBatch() throws Exception {
        List<String> keys = List.of(
            LockKeys.patientSnapshot(first.pid()), LockKeys.patientSnapshot(second.pid()));
        List<Future<Integer>> requests = locks.execute(keys, () -> {
            Future<Integer> left = pool.submit(() -> review(first, second));
            Future<Integer> right = pool.submit(() -> review(second, first));
            awaitBlocked(2);
            return List.of(left, right);
        });
        assertThat(List.of(requests.getFirst().get(10, TimeUnit.SECONDS),
            requests.getLast().get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(
                StatusCode.OK_VALUE, StatusCode.BGA_REVIEW_VERSION_MISMATCH_VALUE);
        assertThat(jdbc.queryForList("""
            SELECT reviewed_at FROM patient_bga_records WHERE id IN (?, ?) AND NOT is_deleted
            """, LocalDateTime.class, first.id(), second.id()))
            .containsExactly(REVIEW_TIME, REVIEW_TIME);
        List<PatientSnapshotPB> marked = jdbc.query("""
            SELECT payload FROM patient_snapshots WHERE pid IN (?, ?)
            """, (rs, index) -> ProtoUtils.decodePatientSnapshot(rs.getString(1)),
            first.pid(), second.pid());
        assertThat(marked).extracting(PatientSnapshotPB::getPid)
            .containsExactlyInAnyOrder(first.pid(), second.pid());
        String day = resolver.resolveMonitoringDates(List.of(TIME), DEPT)
            .get(TIME).getFirst().toString();
        assertThat(marked).allSatisfy(data -> {
            assertThat(data.getStatisticsDate()).isEqualTo(day);
            assertThat(data.getBgaRecordLmaIso8601()).isNotBlank();
        });
    }

    @Test
    void currentVersionOfASignedRowStillPreventsTheWholeBatch() {
        jdbc.update("""
            UPDATE patient_bga_records SET reviewed_at = ?, reviewed_by = 'previous',
                reviewed_by_account_name = '原审核人' WHERE id = ?
            """, TIME, second.id());
        Viewed signed = load(second.pid(), second.id());
        assertThat(review(first, signed)).isEqualTo(StatusCode.BGA_RECORD_ALREADY_REVIEWED_VALUE);
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_bga_records
            WHERE (id = ? AND reviewed_by IS NULL AND reviewed_at IS NULL)
               OR (id = ? AND reviewed_by = 'previous'
                   AND reviewed_by_account_name = '原审核人' AND reviewed_at = ?)
            """, Integer.class, first.id(), second.id(), TIME)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM patient_snapshots WHERE pid IN (?, ?)",
            Integer.class, first.pid(), second.pid())).isZero();
    }

    @Test
    void aSourceOnlyChangeOrMissingVersionRejectsTheWholeBatch() {
        jdbc.update("UPDATE patient_bga_records SET lis_item_code = 'NEW' WHERE id = ?",
            second.id());
        assertThat(review(first, second)).isEqualTo(StatusCode.BGA_REVIEW_VERSION_MISMATCH_VALUE);
        ReviewPatientBgaRecordsReq partial = ReviewPatientBgaRecordsReq.newBuilder()
            .addId(first.id()).addId(second.id()).putExpectedVersion(first.id(), first.version())
            .setReviewTimeIso8601(TimeUtils.toIso8601String(REVIEW_TIME, "UTC")).build();
        assertThat(service.reviewPatientBgaRecords(ProtoUtils.protoToJson(partial))
            .getRt().getCode()).isEqualTo(StatusCode.BGA_REVIEW_VERSION_MISMATCH_VALUE);
        assertThat(review(first, load(second.pid(), second.id()))).isEqualTo(StatusCode.OK_VALUE);
    }

    private int reviewAfterChange(Runnable change) throws Exception {
        Future<Integer> pending = recordLocks.byId(second.id(), owner -> {
            assertThat(owner).isEqualTo(second.pid());
            Future<Integer> request = pool.submit(() -> review(first, second));
            awaitBlocked(1);
            change.run();
            return request;
        }, null);
        int code = pending.get(10, TimeUnit.SECONDS);
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_bga_records WHERE id IN (?, ?)
              AND reviewed_by IS NULL AND reviewed_by_account_name IS NULL AND reviewed_at IS NULL
            """, Integer.class, first.id(), second.id())).isEqualTo(2);
        return code;
    }

    private void awaitBlocked(int expected) {
        int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
        // 已存在的业务锁行上，第二个审核可能排在第一个审核之后，沿等待链核实两个连接。
        await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
            WITH RECURSIVE blocked(pid) AS (
                SELECT ?::int
                UNION
                SELECT a.pid FROM pg_stat_activity a
                JOIN blocked b ON b.pid = ANY(pg_blocking_pids(a.pid))
                WHERE a.datname = current_database() AND a.wait_event_type = 'Lock'
                  AND a.query LIKE '%app_transaction_locks%'
            )
            SELECT count(*) - 1 FROM blocked
            """, Integer.class, holder) == expected);
    }

    private Viewed view() {
        long pid = jdbc.queryForObject(
            "INSERT INTO patient_records (dept_id) VALUES (?) RETURNING id", Long.class, DEPT);
        long id = jdbc.queryForObject("""
            INSERT INTO patient_bga_records
                (pid, dept_id, bga_category_id, effective_time, recorded_by,
                 modified_at, is_deleted)
            VALUES (?, ?, 1, ?, 'author', ?, false) RETURNING id
            """, Long.class, pid, DEPT, TIME, TIME);
        jdbc.update("""
            INSERT INTO patient_bga_record_details
                (record_id, monitoring_param_code, param_value, param_value_str,
                 modified_at, is_deleted)
            VALUES (?, ?, '', '0', ?, false)
            """, id, CODE, TIME);
        return load(pid, id);
    }

    private Viewed load(long pid, long id) {
        String time = TimeUtils.toIso8601String(TIME, "UTC");
        GetPatientBgaRecordsResp page = service.getPatientBgaRecords(ProtoUtils.protoToJson(
            GetPatientBgaRecordsReq.newBuilder().setPid(pid)
                .setQueryStartIso8601(time).setQueryEndIso8601(time).build()));
        assertThat(page.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return new Viewed(pid, id, page.getReviewVersionOrThrow(id));
    }

    private int review(Viewed left, Viewed right) {
        return service.reviewPatientBgaRecords(ProtoUtils.protoToJson(
            ReviewPatientBgaRecordsReq.newBuilder().addId(left.id()).addId(right.id())
                .putExpectedVersion(left.id(), left.version())
                .putExpectedVersion(right.id(), right.version())
                .setReviewTimeIso8601(TimeUtils.toIso8601String(REVIEW_TIME, "UTC"))
                .build())).getRt().getCode();
    }

    private static final String DEPT = "bga-review-concurrency";
    private static final String CODE = "bga-review-concurrency-zero";
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 1, 15, 8, 30);
    // 跨日审核应标记两名患者各自的记录日。
    private static final LocalDateTime REVIEW_TIME = TIME.plusDays(1);
    @Autowired private StatsDayWindowResolver resolver;
    @Autowired private BgaService service;
    @Autowired private BgaRecordWriter writer;
    @Autowired private BgaRecordLocks recordLocks;
    @Autowired private LockExecutor locks;
    @Autowired private JdbcTemplate jdbc;
    private final ExecutorService pool = new DelegatingSecurityContextExecutorService(
        Executors.newFixedThreadPool(2));
    private Viewed first;
    private Viewed second;
}
