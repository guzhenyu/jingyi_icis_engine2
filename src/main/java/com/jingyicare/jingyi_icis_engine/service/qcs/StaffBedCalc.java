package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.BedCount;
import com.jingyicare.jingyi_icis_engine.entity.users.Account;
import com.jingyicare.jingyi_icis_engine.entity.users.DepartmentAccount;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacRole;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcStaffRoleItemPB;
import com.jingyicare.jingyi_icis_engine.repository.users.AccountRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.DepartmentAccountRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacRoleRepository;
import com.jingyicare.jingyi_icis_engine.service.patients.bed.BedMetaReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 医师、护士床位比均按统计期末的在岗关系数和开放床位数计算。 */
@Component
@RequiredArgsConstructor
final class StaffBedCalc {
    void calculate(List<String> deptIds, List<Integer> roles, /* OUT */ QcSeries series) {
        if (roles.isEmpty() || deptIds.isEmpty()) return;

        // 全期结果等于最后一个月末的状态。只查全期时保留一个期末位置。
        int periods = Math.max(1, series.months().size());
        int[] staffChanges = new int[periods + 1];
        int[] bedChanges = new int[periods];
        List<Assignment> assignments = new ArrayList<>();
        for (String dept : deptIds) {
            int previous = 0;
            for (BedCount row : beds.findBedCountHistory(dept)) {
                LocalDateTime at = row.getEffectiveTime();
                if (at == null) continue;
                if (!at.isBefore(series.end())) break;
                int current = Objects.requireNonNullElse(row.getBedCount(), 0);
                bedChanges[series.index(at)] += current - previous;
                previous = current;
            }

            // 保留历史上曾有效的软删除关系。期末恰好入职不计、恰好离职仍计。
            for (DepartmentAccount row : staff.findByDeptIdAndPrimaryRoleIdIn(dept, roles)) {
                LocalDateTime start = row.getStartDate();
                LocalDateTime end = row.getDeletedAt();
                if (start == null || !start.isBefore(series.end())) continue;
                int first = series.index(start);
                int limit = end == null || !end.isBefore(series.end())
                    ? periods : series.index(end);
                if (first >= limit) continue;
                staffChanges[first]++;
                staffChanges[limit]--;
                if (series.details()) assignments.add(new Assignment(row, first, limit));
            }
        }

        int headcount = 0;
        int capacity = 0;
        for (int i = 0; i < periods; i++) {
            headcount += staffChanges[i];
            capacity += bedChanges[i];
            if (!series.months().isEmpty()) series.months().get(i).add(headcount, capacity);
        }
        series.total().add(headcount, capacity);

        if (assignments.isEmpty()) return;
        List<Long> ids = assignments.stream().map(a -> a.row().getEmployeeId())
            .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> names = accounts.findByIdIn(ids).stream()
            .collect(Collectors.toMap(Account::getId, Account::getName, (a, b) -> a));
        Map<Integer, String> titles = roleRepo.findAll().stream()
            .collect(Collectors.toMap(RbacRole::getId, RbacRole::getName, (a, b) -> a));

        Comparator<String> byId = Comparator.nullsLast(Comparator.naturalOrder());
        assignments.sort(Comparator.comparing((Assignment a) -> a.row().getDeptId(), byId)
            .thenComparing(a -> a.row().getAccountId(), byId));
        for (Assignment assignment : assignments) {
            DepartmentAccount row = assignment.row();
            IcuQcStaffRoleItemPB detail = IcuQcStaffRoleItemPB.newBuilder()
                .setEmployeeId(Objects.requireNonNullElse(row.getEmployeeId(), 0L))
                .setAccountId(Objects.toString(row.getAccountId(), ""))
                .setAccountName(names.getOrDefault(row.getEmployeeId(), ""))
                .setDeptId(Objects.toString(row.getDeptId(), ""))
                .setPrimaryRoleName(titles.getOrDefault(row.getPrimaryRoleId(), ""))
                .setStartTimeIso8601(TimeUtils.toIso8601String(row.getStartDate(), series.zoneId()))
                .setEndTimeIso8601(TimeUtils.toIso8601String(row.getDeletedAt(), series.zoneId()))
                .build();
            if (assignment.limit() == periods) series.total().staff().add(detail);
            if (series.months().isEmpty()) continue;
            for (int i = assignment.first(); i < assignment.limit(); i++) {
                series.months().get(i).staff().add(detail);
            }
        }
    }

    private record Assignment(DepartmentAccount row, int first, int limit) {}

    private final DepartmentAccountRepository staff;
    private final AccountRepository accounts;
    private final RbacRoleRepository roleRepo;
    private final BedMetaReader beds;
}
