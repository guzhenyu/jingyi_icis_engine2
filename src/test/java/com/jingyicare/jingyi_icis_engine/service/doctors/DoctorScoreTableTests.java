package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import jakarta.persistence.EntityManager;

import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.google.protobuf.Message;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddDeptDoctorScoreTypesReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class DoctorScoreTableTests extends DoctorScoreDatabaseFixture {
    @Test
    void fiveTypesShareTheSameInstantButNeverShareIdsOrVersions() {
        assertThat(menus.addDeptDoctorScoreTypes(ProtoUtils.protoToJson(
            AddDeptDoctorScoreTypesReq.newBuilder().setDeptId(DEPT)
                .addScoreTypeCode("Caprini2013").build())).getRt().getCode()).isZero();
        long original = existingCaprini();
        long apache = create("ApacheII", ApacheIIScorePB.newBuilder().setAge(65).build());
        long sofa = create("Sofa", SOFAScorePB.getDefaultInstance());
        long padua = create("Padua", VTEPaduaScorePB.getDefaultInstance());
        long current = create("Caprini2013", VTECapriniScorePB.getDefaultInstance());
        assertThat(List.of(original, apache, sofa, padua, current)).doesNotHaveDuplicates();

        DoctorScoreEntry all = snapshotAfterWrite();
        assertThat(all.getApacheIi(0).getId()).isEqualTo(apache);
        assertThat(all.getApacheIi(0).getScore().getAge()).isEqualTo(65);
        assertThat(all.getSofa(0).getId()).isEqualTo(sofa);
        assertThat(all.getVtePadua(0).getId()).isEqualTo(padua);
        assertThat(all.getVteCaprini(0).getId()).isEqualTo(original);
        assertThat(all.getVteCaprini(0).getScore().getTotalScore()).isEqualTo(7);
        assertThat(all.getVteCaprini2013(0).getId()).isEqualTo(current);
        String version = all.getVteCaprini(0).getVersion();
        assertThat(writer.delete("Caprini2013", original, version).getCode()).isNotZero();
        assertThat(writer.delete("Caprini2013", current, version).getCode()).isNotZero();
        assertThat(days(0, false, DAY).getFirst().getDoctorScore()).isEqualTo(all);
        assertThat(writer.delete("Caprini", original, version).getCode()).isZero();
        DoctorScoreEntry remaining = all.toBuilder().clearVteCaprini().build();
        assertThat(days(1, false, DAY).getFirst().getDoctorScore()).isEqualTo(remaining);
        assertThat(days(1, true, DAY).getFirst().getDoctorScore()).isEqualTo(remaining);
        assertThat(count("doctor_scores")).isEqualTo(5);
    }

    private long create(String code, Message draft) {
        Pair<ReturnCode, Long> saved = writer.save(code, pid, null, iso(start(0)), "", "",
            draft, missing(code, draft), "");
        assertThat(saved.getFirst().getCode()).isZero();
        return saved.getSecond();
    }

    // 院内版仅允许操作已有记录。直接在统一表准备该版本的存档。
    private long existingCaprini() {
        DoctorScoreAssessmentPB data = DoctorScoreAssessmentPB.newBuilder()
            .setRuleVersion("CapriniLegacy").setComplete(true)
            .setVteCaprini(VTECapriniScorePB.newBuilder().setTotalScore(7)).build();
        return scores.save(DoctorScore.builder().pid(pid).deptId(DEPT).type("Caprini")
            .scoreTime(start(0)).scoredBy("admin").totalScore(7).complete(true)
            .assessmentPb(Base64.getEncoder().encodeToString(data.toByteArray()))
            .isDeleted(false).modifiedAt(start(0)).build()).getId();
    }

    @Test
    void repeatedInitializationLeavesSavedScoresUntouched() {
        long id = create("Sofa", SOFAScorePB.getDefaultInstance());
        DoctorScore stored = scores.findById(id).orElseThrow();
        DoctorScoreEntry day = snapshotAfterWrite();
        doctorConfig.initialize();
        doctorConfig.initialize();
        assertThat(count("doctor_scores")).isOne();
        assertThat(scores.findById(id).orElseThrow()).isEqualTo(stored);
        assertThat(days(0, false, DAY).getFirst().getDoctorScore()).isEqualTo(day);
    }

    private DoctorScoreEntry snapshotAfterWrite() {
        // 快照按秒记录时间。写入和生成同秒时必须重查，热读测试从下一秒开始。
        LocalDateTime after = TimeUtils.getNowUtc().plusSeconds(1);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(after);
            return days(1, false, DAY).getFirst().getDoctorScore();
        }
    }

    @Test
    void latestNLoadsOnlyNEntitiesAndReturnsStableChronologicalOrder() {
        LocalDateTime end = start(1);
        List<Long> ids = new ArrayList<>();
        // 写入顺序与时间顺序相反。最近一条和第 4 条均已删除。
        for (int i = 0; i < 8; ++i) {
            long id = saveSofa(null, end.minusMinutes(i)).getSecond();
            ids.add(id);
            if (i == 0 || i == 3) {
                assertThat(writer.delete("Sofa", id, sofaVersion(id)).getCode()).isZero();
            }
        }
        DoctorScoreEntry latest = limitedPage(null, null, 3);
        assertThat(latest.getSofaList().stream().map(row -> row.getId()))
            .containsExactly(ids.get(4), ids.get(2), ids.get(1));
        assertThat(limitedPage(null, null, 3)).isEqualTo(latest);
        assertThat(limitedPage(null, null, 1).getSofa(0)).isEqualTo(latest.getSofa(2));
        DoctorScoreEntry range = limitedPage(end.minusMinutes(5), end.minusMinutes(2), 3);
        assertThat(range.getSofaList().stream().map(row -> row.getId()))
            .containsExactly(ids.get(5), ids.get(4), ids.get(2));
    }

    private DoctorScoreEntry limitedPage(LocalDateTime start, LocalDateTime end, int limit) {
        TransactionTemplate query = new TransactionTemplate(transactions);
        query.setReadOnly(true);
        return query.execute(status -> {
            Session session = entities.unwrap(Session.class);
            int before = session.getStatistics().getEntityCount();
            DoctorScoreEntry page = readWithScoreSql(
                () -> reader.list("Sofa", pid, start, end, limit),
                sql -> assertThat(sql).singleElement().satisfies(statement ->
                    assertThat(statement).containsAnyOf("fetch first ? rows only", "limit ?")));
            assertThat(session.getStatistics().getEntityCount() - before).isEqualTo(limit);
            return page;
        });
    }

    @Test
    void deploymentSqlIsRepeatableAndEnforcesOnlyActiveTypeAndTimeUniqueness()
        throws IOException {
        String ddl = new ClassPathResource("config/db/migrations/2026-12-16-doctor-scores.sql")
            .getContentAsString(StandardCharsets.UTF_8)
            .replace("BEGIN;", "").replace("COMMIT;", "");
        // 测试环境由 Hibernate 建表。另起事务及隔离 schema 验证真实部署的部分唯一索引。
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (Statement sql = connection.createStatement()) {
                sql.execute("CREATE SCHEMA score_ddl_test");
                sql.execute("SET LOCAL search_path TO score_ddl_test");
                sql.execute("CREATE TABLE patient_records (id BIGINT PRIMARY KEY)");
                sql.execute("INSERT INTO patient_records VALUES (1)");
                sql.execute(ddl);
                sql.execute(ddl);
                String insert = """
                    INSERT INTO doctor_scores (type, pid, dept_id, score_time, scored_by,
                        total_score, assessment_pb, modified_at)
                    VALUES ('Sofa', 1, 'dept', '2025-01-01', 'admin', 0, '', now())
                    ON CONFLICT DO NOTHING
                    """;
                assertThat(sql.executeUpdate(insert)).isOne();
                assertThat(sql.executeUpdate(insert)).isZero();
                assertThat(sql.executeUpdate(insert.replace("'Sofa'", "'ApacheII'"))).isOne();
                sql.execute("UPDATE doctor_scores SET is_deleted=TRUE WHERE type='Sofa'");
                assertThat(sql.executeUpdate(insert)).isOne();
            } finally {
                connection.rollback();
                connection.setAutoCommit(autoCommit);
            }
            return null;
        });
    }

    @Autowired private DoctorConfig doctorConfig;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
}
