package com.jingyicare.jingyi_icis_engine.service.qcs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.EntityManager;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.patients.BedCount;
import com.jingyicare.jingyi_icis_engine.entity.users.Account;
import com.jingyicare.jingyi_icis_engine.entity.users.DepartmentAccount;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacRole;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcStaffRoleItemPB;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Transactional
class StaffBedCalcTests extends TestsBase {
    @Test
    void readsHistoryOnceAndCountsAssignmentsAtLocalPeriodEnds() {
        LocalDateTime feb = TimeUtils.fromIso8601String("2025-02-01T00:00+08:00", "UTC");
        LocalDateTime mar = TimeUtils.fromIso8601String("2025-03-01T00:00+08:00", "UTC");
        LocalDateTime start = feb.minusDays(9);
        LocalDateTime end = mar.plusHours(6);
        em.persist(new RbacRole(ROLE, "测试医师", true));
        Account a = account("a");
        Account b = account("b");
        Account c = account("c");
        assign(a, DEPT_B, start, null);
        assign(a, DEPT_A, start.minusDays(10), feb);
        assign(b, DEPT_A, feb.minusHours(1), end);
        assign(c, DEPT_A, feb, mar);
        assign(c, DEPT_B, feb, feb.plusHours(2));
        assign(b, DEPT_B, end, null);
        beds(DEPT_A, start.minusMonths(1), 2);
        beds(DEPT_A, start, 3);
        beds(DEPT_A, feb, 4);
        beds(DEPT_A, feb.plusHours(1), 5);
        beds(DEPT_B, mar, 2);
        beds(DEPT_B, end, 10);
        em.flush();
        em.clear();

        Statistics sql = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean enabled = sql.isStatisticsEnabled();
        sql.setStatisticsEnabled(true);
        try {
            long before = sql.getPrepareStatementCount();
            List<String> depts = List.of(DEPT_B, DEPT_A);
            QcSeries summary = new QcSeries(start, end, ZONE, QcSeries.Mode.SUMMARY);
            calc.calculate(depts, List.of(ROLE), /* OUT */ summary);
            // 两个科室各一次床位和人员关系查询，综述不取姓名和角色名称。
            assertThat(sql.getPrepareStatementCount() - before).isEqualTo(4);
            assertThat(summary.months()).extracting(QcBucket::numerator)
                .containsExactly(3d, 3d, 2d);
            assertThat(summary.months()).extracting(QcBucket::denominator)
                .containsExactly(3d, 5d, 7d);
            assertThat(summary.total().numerator()).isEqualTo(2);
            assertThat(summary.total().denominator()).isEqualTo(7);
            assertThat(summary.total().staff()).isEmpty();
            assertThat(summary.months()).allSatisfy(bucket -> assertThat(bucket.staff()).isEmpty());

            QcSeries legacy = new QcSeries(start, end, ZONE, QcSeries.Mode.MONTH_DETAILS);
            calc.calculate(depts, List.of(ROLE), /* OUT */ legacy);
            assertThat(sql.getPrepareStatementCount() - before).isEqualTo(10);
            for (int i = 0; i < legacy.months().size(); i++) {
                assertThat(legacy.months().get(i).value())
                    .isEqualTo(summary.months().get(i).value());
            }
            assertThat(legacy.months().getFirst().staff())
                .extracting(IcuQcStaffRoleItemPB::getAccountName)
                .containsExactly("医师a", "医师b", "医师a");
            assertThat(legacy.months().get(1).staff())
                .extracting(IcuQcStaffRoleItemPB::getAccountName)
                .containsExactly("医师b", "医师c", "医师a");
            assertThat(legacy.total().staff()).isEqualTo(legacy.months().getLast().staff());
            assertThat(legacy.total().staff()).extracting(IcuQcStaffRoleItemPB::getAccountName)
                .containsExactly("医师b", "医师a");
            assertThat(legacy.total().staff().getFirst().getPrimaryRoleName())
                .isEqualTo("测试医师");

            QcSeries details = new QcSeries(start, end, ZONE, QcSeries.Mode.DETAIL);
            calc.calculate(depts, List.of(ROLE), /* OUT */ details);
            assertThat(sql.getPrepareStatementCount() - before).isEqualTo(16);
            assertThat(details.months()).isEmpty();
            assertThat(details.total().value()).isEqualTo(summary.total().value());
            assertThat(details.total().staff()).isEqualTo(legacy.total().staff());

            QcSeries noRoles = new QcSeries(start, end, ZONE, QcSeries.Mode.MONTH_DETAILS);
            calc.calculate(depts, List.of(), /* OUT */ noRoles);
            assertThat(sql.getPrepareStatementCount() - before).isEqualTo(16);
            assertThat(noRoles.total().denominator()).isZero();
        } finally {
            sql.setStatisticsEnabled(enabled);
        }
    }

    private Account account(String id) {
        Account account = new Account();
        account.setAccountId("qc-staff-" + id);
        account.setName("医师" + id);
        em.persist(account);
        return account;
    }

    private void assign(
        Account employee, String dept, LocalDateTime start, LocalDateTime end
    ) {
        em.persist(DepartmentAccount.builder().employeeId(employee.getId())
            .accountId(employee.getAccountId()).deptId(dept).primaryRoleId(ROLE)
            .startDate(start).isDeleted(end != null).deletedAt(end).build());
    }

    private void beds(String dept, LocalDateTime start, int count) {
        em.persist(BedCount.builder().deptId(dept).effectiveTime(start)
            .bedCount(count).isDeleted(false).build());
    }

    private static final String ZONE = "Asia/Shanghai";
    private static final String DEPT_A = "qc-staff-a";
    private static final String DEPT_B = "qc-staff-b";
    private static final int ROLE = 91320;

    @Autowired private EntityManager em;
    @Autowired private StaffBedCalc calc;
}
