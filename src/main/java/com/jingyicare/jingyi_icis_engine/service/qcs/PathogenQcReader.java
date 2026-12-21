package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.qcs.PathogenQcRepository;
import com.jingyicare.jingyi_icis_engine.repository.qcs.PathogenQcRepository.*;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 按患者批读。仅保留检验和用药事实，查询中不加快照写锁、不生成或回写患者快照。 */
@Component
@RequiredArgsConstructor
class PathogenQcReader {
    record Result(String name, String reportId, LocalDateTime modified) {}

    static final class Cache {
        private void accept(CachedDay day, String hisId) {
            PatientSnapshotPB pb = ProtoUtils.decodePatientSnapshot(day.getPayload());
            if (pb == null || pb.getPid() != day.getPid()
                || !day.getDay().toString().equals(pb.getStatisticsDate())) return;
            if (current(pb.getMedicationExecutionSaIso8601(),
                pb.getMedicationExecutionLmaIso8601())) {
                for (MedicationExecutionDayEntryPB row : pb.getMedicationExecutionsList()) {
                    if (!row.getStartTimeIso8601().isBlank()) {
                        doses.put(row.getExecutionId(), row);
                    }
                }
            }
            if (!current(pb.getLisItemSaIso8601(), pb.getLisItemLmaIso8601())) return;
            for (List<PatientLisItemPB> items : List.of(pb.getLisItemsList(),
                pb.getLisCollectionSupplementsList())) {
                for (PatientLisItemPB item : items) {
                    if (!hisId.equals(item.getHisPid())) continue;
                    for (PatientLisResultPB row : item.getResultsList()) {
                        if (!item.getReportId().equals(row.getReportId())) continue;
                        tests.put(row.getId(), new Result(row.getExternalParamName(),
                            item.getReportId(), LisMapper.time(row.getModifiedAtIso8601())));
                    }
                }
            }
        }

        private static boolean current(String saved, String modified) {
            LocalDateTime at = LisMapper.time(saved);
            if (at == null) return false;
            if (modified.isBlank()) return true;
            LocalDateTime changed = LisMapper.time(modified);
            return changed != null && changed.isBefore(at);
        }

        // 快照没有外部 LIS 写入通知。用源表的有效 ID、版本及最新报告头核实采样和撤回。
        String name(Sample row) {
            Result saved = tests.get(row.getResultId());
            if (saved != null && saved.reportId().equals(row.getReportId())
                && saved.modified() != null && saved.modified().equals(row.getModified())) {
                return saved.name();
            }
            return Objects.toString(row.getName(), "");
        }

        MedicationExecutionDayEntryPB dose(Execution row) {
            LocalDateTime start = row.getFirstAction() == null
                ? row.getStartTime() : row.getFirstAction();
            if (start == null) return null;
            MedicationExecutionDayEntryPB cached = doses.get(row.getExecutionId());
            if (cached != null && cached.getOrderGroupId() == row.getGroupId()
                && start.equals(LisMapper.time(cached.getStartTimeIso8601()))
                && cached.getAdministrationRouteCode().equals(row.getRouteCode())
                && cached.getAdministrationRouteName()
                    .equals(Objects.toString(row.getRouteName(), ""))
                && sameDosage(row, cached)) return cached;
            return PathogenQcMapper.toExecutionPB(row, start);
        }

        // 外部更正可能只覆盖执行药品，时间、途径及执行 ID 均未变化。
        private static boolean sameDosage(Execution row, MedicationExecutionDayEntryPB cached) {
            String source = row.getDosage();
            if (source == null || source.isBlank()) {
                return cached.getEffectiveDosageGroup().getMdCount() == 0;
            }
            return source.equals(ProtoUtils.encodeDosageGroup(cached.getEffectiveDosageGroup()));
        }

        private final Map<Long, MedicationExecutionDayEntryPB> doses = new HashMap<>();
        private final Map<Long, Result> tests = new HashMap<>();
    }

    List<HisOrder> orders(List<Long> ids, LocalDateTime end) {
        return repository.orders(ids, end);
    }

    List<Execution> executions(List<Long> ids, LocalDateTime end) {
        return repository.executions(ids, end, MedicationOrderEnums.VALIDITY_CANCELED);
    }

    List<Sample> samples(List<Long> ids, LocalDateTime end) {
        return repository.samples(ids, end);
    }

    Map<Long, Cache> snapshots(List<Long> ids, Map<Long, PatientRecord> patients,
        LocalDateTime end, String zone) {
        Map<Long, Cache> byPid = new HashMap<>();
        LocalDateTime from = end;
        for (Long id : ids) {
            byPid.put(id, new Cache());
            LocalDateTime at = patients.get(id).getAdmissionTime();
            if (at.isBefore(from)) from = at;
        }
        // 监测日和出入量日可跨午夜。实际范围以事件时刻为准。
        LocalDate first = TimeUtils.getLocalDateTimeFromUtc(from, zone).toLocalDate().minusDays(1);
        LocalDate last = TimeUtils.getLocalDateTimeFromUtc(end, zone).toLocalDate().plusDays(1);
        try (Stream<CachedDay> days = repository.days(ids, first, last)) {
            days.forEach(day -> byPid.get(day.getPid()).accept(day,
                patients.get(day.getPid()).getHisPatientId()));
        }
        return byPid;
    }

    private final PathogenQcRepository repository;
}
