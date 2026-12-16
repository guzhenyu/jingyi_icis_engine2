package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaSourceService;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

/** 在患者及科室锁内读取一个来源。先完成全部校验，再区分替换、撤回和保留。 */
@Service
@RequiredArgsConstructor
public class BgaSyncService {
    public record Plan(
        List<PatientBgaRecord> targets, Map<BgaMinute, BgaCandidate> candidates,
        Set<BgaMinute> protectedMinutes, ReturnCode error
    ) {
        private static Plan rejected(ReturnCode error) {
            return new Plan(List.of(), Map.of(), Set.of(), error);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Plan plan(
        PatientRecord patient, LocalDateTime start, LocalDateTime end,
        List<PatientBgaRecord> active, Set<BgaMinute> conflicts, LocalDateTime now
    ) {
        BgaSource source = settings.resolveForSync(patient.getDeptId());
        ReturnCode status = source.config().getRt();
        if (status.getCode() != StatusCode.OK_VALUE) return Plan.rejected(status);

        Map<BgaMinute, BgaCandidate> selected;
        if (source.fromLis()) {
            if (BgaMetaMapper.normalizeCode(patient.getHisPatientId()) == null) {
                return Plan.rejected(config.getReturnCode(StatusCode.BGA_SYNC_HIS_ID_MISSING));
            }
            try {
                selected = lis.read(patient, source.items(), source.results(), start, end);
            } catch (BgaLisReader.InvalidMapping e) {
                return Plan.rejected(ReturnCodeUtils.getReturnCode(
                    config.getConfig().getText().getStatusCodeMsgList(),
                    StatusCode.UNEXPECTED_BGA_PARAM_CODE, e.getMessage()));
            } catch (SettingsStore.DecodeException e) {
                return Plan.rejected(config.getReturnCode(StatusCode.LIS_VOIDED_STATUS_INVALID));
            }
        } else {
            int category = source.config().getSource().getCategoryId();
            try {
                selected = observations.read(patient, category, start, end, now);
            } catch (BgaObservationReader.InvalidObservation e) {
                return Plan.rejected(ReturnCodeUtils.getReturnCode(
                    config.getConfig().getText().getStatusCodeMsgList(),
                    StatusCode.BGA_SYNC_OBSERVATION_INVALID, e.getMessage()));
            }
        }

        // 手工记录和冲突组同时排除候选与旧行。其他自动来源有新值时才就地替换。
        Map<BgaMinute, BgaCandidate> candidates = new LinkedHashMap<>(selected);
        Set<BgaMinute> protectedMinutes = new HashSet<>(conflicts);
        List<PatientBgaRecord> targets = new ArrayList<>();
        for (PatientBgaRecord row : active) {
            BgaMinute key = BgaMinute.of(row);
            if (conflicts.contains(key) || !source.manages(key.categoryId())
                || BgaSource.manual(row)) {
                candidates.remove(key);
                protectedMinutes.add(key);
            } else if (candidates.containsKey(key) || source.owns(row)) {
                targets.add(row);
            } else {
                protectedMinutes.add(key);
            }
        }
        return new Plan(targets, candidates, protectedMinutes, null);
    }

    private final ConfigProtoService config;
    private final BgaSourceService settings;
    private final BgaLisReader lis;
    private final BgaObservationReader observations;
}
