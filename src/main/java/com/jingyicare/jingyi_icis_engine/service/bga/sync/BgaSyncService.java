package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordDetailRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordJdbc;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader.LegacyMappings;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 患者锁内按整个检测分钟比对。只用同一批历史记录判断保护、更新与撤回。 */
@Service
@RequiredArgsConstructor
public class BgaSyncService {
    public record Outcome(
        List<LocalDateTime> changed, Set<BgaMinute> skippedMinutes, Set<BgaMinute> ambiguousMinutes,
        boolean reload, String warning
    ) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome sync(
        PatientRecord patient, LocalDateTime start, LocalDateTime end,
        List<PatientBgaRecord> active, BgaMinute.Index minutes,
        CurrentAccount account, LocalDateTime now
    ) {
        String dept = patient.getDeptId();
        LegacyMappings mappings = meta.legacyMappings(dept);
        LegacyBgaReader.Result source = sources.read(
            patient, mappings, minutes.occupied(), start, end, now);
        Map<BgaMinute, BgaCandidate> candidates = source.candidates();
        Set<BgaMinute> skipped = new HashSet<>(minutes.conflicts());
        skipped.addAll(source.deviceDuplicates());
        Set<Integer> skippedCategories = new HashSet<>(mappings.retired());
        String warning = null;
        if (source.lisUnavailable() != null) {
            skippedCategories.addAll(mappings.lisItems().keySet());
            warning = source.lisUnavailable() + "，已跳过 LIS 类别并保留已有记录";
        }

        // 从候选和可变更历史两端同时排除，避免查空清扫或同一分钟又插入一条。
        List<PatientBgaRecord> targets = new ArrayList<>();
        for (PatientBgaRecord row : active) {
            BgaMinute key = BgaMinute.of(row);
            if (skippedCategories.contains(key.categoryId())) skipped.add(key);
            if (skipped.contains(key)
                || Boolean.TRUE.equals(row.getFromMonitoring())
                || (row.getRawRecordId() == null && StrUtils.isBlank(row.getLisItemCode()))) {
                candidates.remove(key);
                continue;
            }
            // 只有 LIS 候选允许更正或替换。查空只撤回当前来源管理的自动记录。
            boolean sameSource = mappings.usesDevice(key.categoryId())
                ? row.getRawRecordId() != null : row.getRawRecordId() == null;
            if (candidates.containsKey(key)
                || (sameSource && meta.isValidCategory(key.categoryId()))) {
                targets.add(row);
            }
        }

        Map<Long, List<PatientBgaRecordDetail>> byRecord = reader.detailsByRecord(targets);
        Set<LocalDateTime> changed = new LinkedHashSet<>();
        List<PatientBgaRecordDetail> additions = new ArrayList<>();
        for (PatientBgaRecord row : targets) {
            BgaMinute key = BgaMinute.of(row);
            BgaCandidate next = candidates.remove(key);
            List<PatientBgaRecordDetail> old = byRecord.getOrDefault(row.getId(), List.of());
            if (next == null) {
                row.setIsDeleted(true);
                row.setDeletedBy(account.autoAcctId());
                row.setDeletedByAccountName(account.acctName());
                row.setDeletedAt(now);
                old.forEach(detail -> deleteDetail(detail, account, now));
                changed.add(row.getEffectiveTime());
                continue;
            }

            boolean newSource = !Objects.equals(row.getRawRecordId(), next.rawRecordId())
                || !Objects.equals(BgaMetaMapper.normalizeCode(row.getLisItemCode()),
                    next.lisItemCode());
            boolean newValues = syncDetails(row.getId(), next.details(), old, account, now,
                additions);
            // 不为对齐历史秒值重写数据。时间和来源相同的复查也不得刷新审核及修改信息。
            if (!newSource && !newValues) continue;
            changed.add(row.getEffectiveTime());
            if (newSource) setSource(row, next, account);
            row.setDeptId(dept);
            row.setBgaCategoryName(meta.categoryName(key.categoryId()));
            row.setEffectiveTime(key.time());
            row.setReviewedBy(null);
            row.setReviewedByAccountName(null);
            row.setReviewedAt(null);
            modify(row, account, now);
            changed.add(key.time());
        }

        List<PatientBgaRecord> devices = new ArrayList<>();
        for (BgaCandidate next : candidates.values()) {
            BgaMinute key = next.key();
            PatientBgaRecord row = PatientBgaRecord.builder()
                .pid(patient.getId()).deptId(dept).bgaCategoryId(key.categoryId())
                .bgaCategoryName(meta.categoryName(key.categoryId()))
                .effectiveTime(key.time()).isDeleted(false).build();
            setSource(row, next, account);
            modify(row, account, now);
            if (next.rawRecordId() != null) {
                devices.add(row);
                continue;
            }
            long id = records.save(row).getId();
            syncDetails(id, next.details(), List.of(), account, now, additions);
            changed.add(key.time());
        }

        Map<Long, Long> inserted = PatientBgaRecordJdbc.insertDeviceRecords(jdbc, devices);
        for (PatientBgaRecord row : devices) {
            BgaMinute key = BgaMinute.of(row);
            Long id = inserted.get(row.getRawRecordId());
            if (id == null) {
                skipped.add(key);
                continue;
            }
            syncDetails(id, candidates.get(key).details(), List.of(), account, now, additions);
            changed.add(key.time());
        }
        if (!additions.isEmpty()) details.saveAll(additions);
        // 并发插入由另一事务完成，只重读页面，不为跳过的分钟作废护理单。
        boolean reload = !changed.isEmpty() || inserted.size() != devices.size();
        return new Outcome(
            List.copyOf(changed), skipped, source.ambiguousMinutes(), reload, warning);
    }

    private void setSource(PatientBgaRecord row, BgaCandidate next, CurrentAccount account) {
        row.setRawRecordId(next.rawRecordId());
        row.setLisItemCode(next.lisItemCode());
        row.setRecordedAt(next.recordedAt());
        row.setRecordedBy(account.autoAcctId());
        row.setRecordedByAccountName(account.acctName());
    }

    private void modify(PatientBgaRecord row, CurrentAccount account, LocalDateTime now) {
        row.setModifiedBy(account.autoAcctId());
        row.setModifiedByAccountName(account.acctName());
        row.setModifiedAt(now);
    }

    private boolean syncDetails(
        long id, List<Detail> proposed, List<PatientBgaRecordDetail> existing,
        CurrentAccount account, LocalDateTime now, /* OUT */ List<PatientBgaRecordDetail> additions
    ) {
        Map<String, PatientBgaRecordDetail> remaining = new LinkedHashMap<>();
        for (PatientBgaRecordDetail detail : existing) {
            remaining.put(detail.getMonitoringParamCode(), detail);
        }
        boolean changed = false;
        for (Detail next : proposed) {
            PatientBgaRecordDetail detail = remaining.remove(next.monitoringParamCode());
            if (detail == null) {
                detail = PatientBgaRecordDetail.builder().recordId(id)
                    .monitoringParamCode(next.monitoringParamCode()).isDeleted(false).build();
                additions.add(detail);
            } else if (Objects.equals(detail.getParamValue(), next.paramValue())
                && Objects.equals(detail.getParamValueStr(), next.paramValueStr())) {
                continue;
            }
            detail.setParamValue(next.paramValue());
            detail.setParamValueStr(next.paramValueStr());
            detail.setModifiedBy(account.autoAcctId());
            detail.setModifiedAt(now);
            changed = true;
        }
        remaining.values().forEach(detail -> deleteDetail(detail, account, now));
        return changed || !remaining.isEmpty();
    }

    private void deleteDetail(
        PatientBgaRecordDetail detail, CurrentAccount account, LocalDateTime now
    ) {
        detail.setIsDeleted(true);
        detail.setDeletedBy(account.autoAcctId());
        detail.setDeletedAt(now);
    }

    private final BgaMetaReader meta;
    private final LegacyBgaReader sources;
    private final BgaReader reader;
    private final JdbcTemplate jdbc;
    private final PatientBgaRecordRepository records;
    private final PatientBgaRecordDetailRepository details;
}
