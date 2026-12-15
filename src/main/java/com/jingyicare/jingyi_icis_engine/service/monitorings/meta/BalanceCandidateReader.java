package com.jingyicare.jingyi_icis_engine.service.monitorings.meta;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader.DrainageSegment;

/** 在快照事务内只读患者有效分组及引流管，不初始化分组、不申请额外业务锁。 */
@Component
public class BalanceCandidateReader {
    public BalanceCandidateReader(
        PatientMonMetaReader metadata, DeptMonMetaReader departments,
        PatientDrainageReader drainage, Config config,
        @Value("${monitoring.enable_drainage:true}") boolean enableDrainage,
        @Value("${monitoring.enable_drainage_params:true}") boolean enableDetails
    ) {
        this.metadata = metadata;
        this.departments = departments;
        this.drainage = drainage;
        this.enableDrainage = enableDrainage;
        this.details = enableDetails ? config.getTube().getTubeSetting().getParamList() : List.of();
    }

    public Map<StatsDayWindow, List<String>> codesByDay(
        long pid, String deptId, List<StatsDayWindow> windows
    ) {
        if (windows.isEmpty()) return Map.of();
        Set<String> fixed = new TreeSet<>();
        boolean hasOutput = false;
        for (MonitoringGroupPB group : metadata.listBalanceGroups(pid, deptId)) {
            int role = group.getBalanceRole();
            if (role != MonEnums.BALANCE_TYPE_IN && role != MonEnums.BALANCE_TYPE_OUT) continue;
            if (role == MonEnums.BALANCE_TYPE_OUT) hasOutput = true;
            // 保留组内不参加合计的附属项，方向统一在查询时解释。
            group.getMonitoringParamList().forEach(param -> fixed.add(param.getCode()));
        }
        // 只有这两个合计会回写到实记表。平衡量组的展示列已按分组角色排除。
        fixed.removeIf(MonEnums::isHourlyTotal);

        // 与实时统计一致，只有出量组展开引流管。多日共用一次管道读取，逐日判断在管范围。
        List<DrainageSegment> segments = enableDrainage && hasOutput
            ? loadSegments(pid, windows) : List.of();
        // 仅批量校验实际涉及的编码，不展开全院字典和所有管道的子项。
        Set<String> lookup = new TreeSet<>(fixed);
        segments.forEach(tube -> lookup.add(tube.paramCode()));
        Set<String> valid = departments.getMonitoringParams(deptId, lookup).keySet();
        fixed.retainAll(valid);
        Map<StatsDayWindow, List<String>> result = new HashMap<>();
        for (StatsDayWindow day : windows) {
            Set<String> codes = new TreeSet<>(fixed);
            for (DrainageSegment tube : segments) {
                if (!tube.overlaps(day.balanceStartUtc(), day.balanceEndUtc())) continue;
                String main = tube.paramCode();
                if (!valid.contains(main)) continue;
                codes.add(main);
                for (MonitoringParamPB detail : details) {
                    codes.add(main + "_" + detail.getCode());
                }
            }
            result.put(day, List.copyOf(codes));
        }
        return Map.copyOf(result);
    }

    private List<DrainageSegment> loadSegments(long pid, List<StatsDayWindow> windows) {
        LocalDateTime start = windows.stream().map(StatsDayWindow::balanceStartUtc)
            .min(LocalDateTime::compareTo).orElseThrow();
        LocalDateTime end = windows.stream().map(StatsDayWindow::balanceEndUtc)
            .max(LocalDateTime::compareTo).orElseThrow();
        return drainage.listSegments(pid, start, end);
    }

    private final PatientMonMetaReader metadata;
    private final DeptMonMetaReader departments;
    private final PatientDrainageReader drainage;
    private final boolean enableDrainage;
    private final List<MonitoringParamPB> details;
}
