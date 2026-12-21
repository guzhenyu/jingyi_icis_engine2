package com.jingyicare.jingyi_icis_engine.service.settings.qcs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.google.protobuf.TextFormat;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;

@Service
@Slf4j
public class IcuQcConfigReader {
    public IcuQcConfigReader(
        @Value("${jingyi.textresources.icis_qc_config}") Resource config,
        @Value("${jingyi.textresources.charset}") String charset,
        SettingsStore store
    ) throws IOException {
        this.store = store;
        Resource builtin = new ClassPathResource("config/pbtxt/icis_qc_config.pb.txt");
        IcuQcConfigPB base = IcuQcConfigRules.normalizeConfig(load(builtin, charset), null);
        IcuQcConfigPB configured = base;
        boolean valid = true;
        if (!builtin.equals(config)) {
            try {
                configured = IcuQcConfigRules.normalizeConfig(load(config, charset), base);
            } catch (IOException | IllegalArgumentException e) {
                log.error("无法加载医院质控配置资源，已暂停统计和配置写入", e);
                valid = false;
            }
        }
        this.defaults = configured;
        this.validDefaults = valid;
    }

    private static IcuQcConfigPB load(Resource resource, String charset) throws IOException {
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(resource.getInputStream(), charset))) {
            IcuQcConfigPB.Builder config = IcuQcConfigPB.newBuilder();
            TextFormat.getParser().merge(reader, config);
            return config.build();
        }
    }

    IcuQcConfigPB defaults() {
        return defaults;
    }

    /** 每次读取当前已提交配置。管理与统计遇到损坏数据时均阻止继续。 */
    @Transactional(readOnly = true)
    public Optional<IcuQcConfigPB> getReportConfig() {
        return validDefaults ? read(true) : Optional.empty();
    }

    /** 治疗端沿用原有回退。空消息补齐诊断规则，保留空角色和量表。 */
    @Transactional(readOnly = true)
    public IcuQcConfigPB getIcuQcConfigPb() {
        return read(false).orElse(defaults);
    }

    private Optional<IcuQcConfigPB> read(boolean strict) {
        IcuQcConfigPB stored;
        try {
            stored = store.getIcuQcConfigPB();
        } catch (SettingsStore.DecodeException e) {
            log.error("无法解码全院质控配置", e);
            return Optional.empty();
        }
        try {
            if (stored == null) return Optional.of(defaults);
            if (strict && stored.getAllFields().isEmpty()) return Optional.empty();
            return Optional.of(IcuQcConfigRules.normalizeConfig(stored, defaults));
        } catch (IllegalArgumentException e) {
            log.error("全院质控配置存在无效规则", e);
            if (strict) return Optional.empty();
            // 其他统计规则的错误不应改变治疗端已有的诊断与告警开关。
            return Optional.of(IcuQcConfigRules.normalizeConfig(defaults.toBuilder()
                .setSepsisSepticShockDiagnosis(stored.getSepsisSepticShockDiagnosis()).build(),
                defaults));
        }
    }

    private final SettingsStore store;
    private final IcuQcConfigPB defaults;
    private final boolean validDefaults;
}
