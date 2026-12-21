package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.qcs.PathogenQcRepository;
import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository.*;
import com.jingyicare.jingyi_icis_engine.repository.qcs.PathogenQcRepository.Sample;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

/** 复用快照事实，与外部 LIS 更正及撤回事务核对。 */
@Component
@RequiredArgsConstructor
class PathogenQcReader {
    record Result(String name, String reportId, LocalDateTime modified) {}

    static final class Cache {
        Cache(QcPatientFacts facts) {
            doses = facts.doses();
            for (PatientLisItemPB item : facts.lis()) {
                if (!facts.patient().getHisPatientId().equals(item.getHisPid())) continue;
                for (PatientLisResultPB row : item.getResultsList()) {
                    if (!item.getReportId().equals(row.getReportId())) continue;
                    tests.put(row.getId(), new Result(row.getExternalParamName(),
                        item.getReportId(), LisMapper.time(row.getModifiedAtIso8601())));
                }
            }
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

        private final Map<Long, MedicationExecutionDayEntryPB> doses;
        private final Map<Long, Result> tests = new HashMap<>();
    }

    List<Sample> samples(List<Long> ids, LocalDateTime end) {
        return repository.samples(ids, end);
    }

    private final PathogenQcRepository repository;
}
