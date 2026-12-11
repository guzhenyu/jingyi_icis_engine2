package com.jingyicare.jingyi_icis_engine.service.tubes;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeRecord;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeRepository;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@Slf4j
public class PatientDrainageReader {
    public PatientDrainageReader(
        Config config, PatientTubeRecordRepository patientTubeRecordRepository,
        TubeTypeRepository tubeTypeRepository
    ) {
        this.drainageTubeType = config.getTube().getDrainageTubeType();
        this.patientTubeRecordRepository = patientTubeRecordRepository;
        this.tubeTypeRepository = tubeTypeRepository;
    }

    /** 返回查询范围内的引流管主项编码，按编码升序去重。 */
    public List<String> listParamCodes(
        Long patientId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return List.copyOf(queryTubeNamesByCode(patientId, startUtc, endUtc).keySet());
    }

    /** 返回按编码排序的引流管主项及管道名称，换管沿用根管道名称。 */
    @Transactional(readOnly = true)
    public List<DrainageParam> listParams(
        Long patientId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return queryTubeNamesByCode(patientId, startUtc, endUtc).entrySet().stream()
            .map(entry -> new DrainageParam(entry.getKey(), entry.getValue()))
            .toList();
    }

    public record DrainageParam(String paramCode, String tubeName) {}

    private Map<String, String> queryTubeNamesByCode(
        Long patientId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        // 兼容旧请求未提供端点时的查询范围。
        LocalDateTime queryStart = startUtc == null ? TimeUtils.getLocalTime(1900, 1, 1) : startUtc;
        LocalDateTime queryEnd = endUtc == null ? TimeUtils.getLocalTime(9999, 1, 1) : endUtc;
        List<PatientTubeRecord> records =
            patientTubeRecordRepository.findByPidAndDateRange(patientId, queryStart, queryEnd);

        List<Integer> typeIds = records.stream().map(PatientTubeRecord::getTubeTypeId).toList();
        Map<Integer, TubeType> typesById = tubeTypeRepository
            .findByIdInAndIsDeletedFalse(typeIds).stream()
            .collect(Collectors.toMap(TubeType::getId, type -> type));

        List<Long> rootIds = records.stream()
            .filter(record -> record.getRootTubeRecordId() != null
                && !record.getId().equals(record.getRootTubeRecordId()))
            .map(PatientTubeRecord::getRootTubeRecordId)
            .toList();
        Map<Long, PatientTubeRecord> rootsById = patientTubeRecordRepository
            .findByIdInAndIsDeletedFalse(rootIds).stream()
            .collect(Collectors.toMap(PatientTubeRecord::getId, record -> record));

        Map<String, String> namesByCode = new TreeMap<>();
        for (PatientTubeRecord record : records) {
            TubeType type = typesById.get(record.getTubeTypeId());
            if (type == null) {
                log.warn("找不到管道类型，tubeTypeId={}", record.getTubeTypeId());
                continue;
            }
            if (!type.getType().equals(drainageTubeType)) continue;

            PatientTubeRecord root = rootsById.get(record.getRootTubeRecordId());
            String tubeName = root == null ? record.getTubeName() : root.getTubeName();
            String paramCode = TubeSetting.getMonitoringParamCode(drainageTubeType, tubeName);
            namesByCode.put(paramCode, tubeName);
        }
        return namesByCode;
    }

    private final String drainageTubeType;
    private final PatientTubeRecordRepository patientTubeRecordRepository;
    private final TubeTypeRepository tubeTypeRepository;
}
