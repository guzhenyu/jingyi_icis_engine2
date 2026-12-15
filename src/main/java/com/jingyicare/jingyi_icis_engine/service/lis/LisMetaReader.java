package com.jingyicare.jingyi_icis_engine.service.lis;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.lis.LisParam;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.ExternalLisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisParamPB;
import com.jingyicare.jingyi_icis_engine.repository.lis.ExternalLisParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.lis.LisParamRepository;

/** 标准码的映射与外部字典分别读取，未登记的外部码也可用于查报告。 */
@Service
@RequiredArgsConstructor
public class LisMetaReader {
    public Map<String, List<String>> mappings(Set<String> standardCodes) {
        if (standardCodes.isEmpty()) return Map.of();
        return params.findAllById(standardCodes).stream()
            .collect(Collectors.toMap(LisParam::getParamCode,
                param -> LisMetaMapper.externalCodes(param.getExternalParamCode())));
    }

    public List<String> externalCodes(String standardCode) {
        return mappings(Set.of(standardCode)).getOrDefault(standardCode, List.of());
    }

    public Map<String, ExternalLisParamPB> externalParams(Set<String> codes) {
        if (codes.isEmpty()) return Map.of();
        return externalParams.findAllById(codes).stream()
            .map(LisMetaMapper::toExternalLisParamPB)
            .collect(Collectors.toMap(ExternalLisParamPB::getParamCode, Function.identity()));
    }

    public List<ExternalLisParamPB> getExternalLisParamList() {
        return externalParams.findAll().stream().map(LisMetaMapper::toExternalLisParamPB)
            .sorted(Comparator.comparingInt(ExternalLisParamPB::getDisplayOrder)
                .thenComparing(ExternalLisParamPB::getParamCode))
            .toList();
    }

    List<LisParamPB> getLisParamList() {
        return params.findAll().stream().map(LisMetaMapper::toLisParamPB)
            .sorted(Comparator.comparingInt(LisParamPB::getDisplayOrder)
                .thenComparing(LisParamPB::getParamCode))
            .toList();
    }

    private final LisParamRepository params;
    private final ExternalLisParamRepository externalParams;
}
