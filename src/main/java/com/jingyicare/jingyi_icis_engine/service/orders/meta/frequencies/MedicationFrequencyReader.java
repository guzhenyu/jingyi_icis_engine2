package com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationFrequency;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationFrequencyRepository;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.search.SearchField;
import com.jingyicare.jingyi_icis_engine.service.search.SearchMatch;
import com.jingyicare.jingyi_icis_engine.service.search.SearchOptions;
import com.jingyicare.jingyi_icis_engine.service.search.TextSearchService;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
@Transactional(readOnly = true)
@Slf4j
public class MedicationFrequencyReader {
    public MedicationFrequencyReader(
        MedicationFrequencyRepository repository, TextSearchService textSearchService
    ) {
        this.repository = repository;
        this.textSearchService = textSearchService;
    }

    public Optional<MedicationFrequencySpec> findActiveByCode(String code) {
        return repository.findByCodeAndIsDeletedFalse(code)
            .map(this::decodeStoredFrequency);
    }

    public String resolveDisplayName(String code) {
        // 医嘱回显独立于排程配置，历史频次即使解码失败也能取到名称。
        MedicationFrequency frequency = repository.findByCodeAndIsDeletedFalse(code).orElse(null);
        if (frequency != null) return frequency.getName();
        return StrUtils.isBlank(code) ? "" : code;
    }

    public static String resolveOnceCode(MedOrderGroupSettingsPB settings) {
        String code = settings.getOnceCode().trim();
        return code.isEmpty() ? MedicationOrderEnums.ONCE_CODE_DEFAULT : code;
    }

    public static boolean isOnceCode(String code, String configuredOnceCode) {
        // 保留已经写入医嘱组的系统默认编码。
        return configuredOnceCode.equals(code)
            || MedicationOrderEnums.ONCE_CODE_DEFAULT.equals(code);
    }

    public Optional<MedicationFrequencySpec> findSchedulingSpec(String code) {
        // 待核对的 HIS 频次沿用临床缺少频次配置时的排程。
        return findActiveByCode(code).filter(spec -> !spec.getIsOnce());
    }

    public void checkIntegrity() {
        for (MedicationFrequency frequency : repository.findAll()) {
            MedicationFrequencySpec spec = decodeStoredFrequency(frequency);
            Optional<String> violation = MedicationFrequencyValidator.findViolation(spec);
            if (violation.isPresent()) {
                throw new IllegalStateException(
                    "无效的频次配置，" + describeFrequency(frequency) + "，" + violation.get());
            }
        }
    }

    public Map<String, MedicationFrequencySpec> findActiveByCodes(Set<String> codes) {
        if (codes.isEmpty()) return Map.of();

        Map<String, MedicationFrequencySpec> result = new HashMap<>();
        for (MedicationFrequency frequency : repository.findByCodeIn(codes)) {
            if (!Boolean.FALSE.equals(frequency.getIsDeleted())) continue;
            MedicationFrequencyMapper.toMedicationFrequencySpecPB(frequency)
                .ifPresent(spec -> result.put(frequency.getCode(), spec));
        }
        return Map.copyOf(result);
    }

    // 签发和模板校验依据字典列，排程才解析频次规则。
    public boolean supportsNursingOrder(String code) {
        return repository.existsByCodeAndIsDeletedFalseAndSupportNursingOrderTrue(code);
    }

    public Set<String> findActiveNursingOrderCodes(Set<String> codes) {
        return codes.isEmpty() ? Set.of() : repository.findActiveNursingOrderCodes(codes);
    }

    public Set<String> findHisUnsupportedNursingOrderCodes(Set<String> codes) {
        if (codes.isEmpty()) return Set.of();

        Set<String> unsupported = new HashSet<>();
        for (MedicationFrequency frequency : repository.findByCodeIn(codes)) {
            if (!Boolean.FALSE.equals(frequency.getIsDeleted())
                || Boolean.TRUE.equals(frequency.getSupportNursingOrder())) continue;
            // 沿用 HIS 未识别频次登记为单次时的准入规则。
            boolean once = MedicationFrequencyMapper.toMedicationFrequencySpecPB(frequency)
                .map(MedicationFrequencySpec::getIsOnce).orElse(false);
            if (!once) unsupported.add(frequency.getCode());
        }
        return unsupported;
    }

    public List<MedicationFrequencySpec> lookupFreq(boolean onlyNursingOrder) {
        return listActive(onlyNursingOrder).stream()
            .sorted(Comparator.comparing(MedicationFrequencySpec::getCode))
            .toList();
    }

    public List<MedicationFrequencySpec> listActive(boolean onlyNursingOrder) {
        return listActiveRows(onlyNursingOrder).stream()
            .map(MedicationFrequencyMapper::toMedicationFrequencySpecPB)
            .flatMap(Optional::stream)
            .toList();
    }

    public List<MedicationFrequencySpec> searchFrequencies(
        String keyword, boolean onlyNursingOrder, int limit
    ) {
        if (limit <= 0) return List.of();

        return listActive(onlyNursingOrder).stream()
            .map(spec -> {
                List<SearchField> fields = List.of(
                    SearchField.literal(spec.getCode()), SearchField.pinyin(spec.getName()));
                SearchMatch match = textSearchService.match(
                    keyword, fields, SearchOptions.standard());
                return new MatchedFrequency(spec, match);
            })
            .filter(result -> result.match().matched())
            .sorted(Comparator.comparingInt((MatchedFrequency result) ->
                    result.match().type().priority())
                .thenComparingInt(result -> result.match().fieldIndex())
                .thenComparing(result -> result.spec().getCode())
                .thenComparingInt(result -> result.spec().getId()))
            .limit(limit)
            .map(MatchedFrequency::spec)
            .toList();
    }

    private List<MedicationFrequency> listActiveRows(boolean onlyNursingOrder) {
        List<MedicationFrequency> frequencies = repository.findByIsDeletedFalse();
        return onlyNursingOrder ? frequencies.stream()
            .filter(frequency -> Boolean.TRUE.equals(frequency.getSupportNursingOrder()))
            .toList() : frequencies;
    }

    private MedicationFrequencySpec decodeStoredFrequency(MedicationFrequency frequency) {
        return MedicationFrequencyMapper.toMedicationFrequencySpecPB(frequency).orElseThrow(() -> {
            String message = "频次 PB 解码失败，" + describeFrequency(frequency);
            log.error(message);
            return new IllegalStateException(message);
        });
    }

    private static String describeFrequency(MedicationFrequency frequency) {
        return "id=" + frequency.getId() + ", code=" + frequency.getCode();
    }

    private record MatchedFrequency(MedicationFrequencySpec spec, SearchMatch match) {}

    private final MedicationFrequencyRepository repository;
    private final TextSearchService textSearchService;
}
