package com.jingyicare.jingyi_icis_engine.service.reports.compactreport;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import javax.imageio.ImageIO;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisArchive.NursingReportCompactArchivePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourceMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportCompact.CompactReportTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.archives.ArchiveService;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataService;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataService.DataSourcesResult;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.common.JfkImageUtils;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.JfkSignatureValueResolver;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkrenderer.JfkPdfRenderer;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkrenderer.JfkRenderException;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkrenderer.JfkRenderResult;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class CompactReportService {
    public CompactReportService(
        @Autowired ConfigProtoService protoService,
        @Autowired ReportProperties reportProperties,
        @Autowired ResourceLoader resourceLoader,
        @Autowired CompactReportTemplateLoader templateLoader,
        @Autowired CompactReportDataSourceBuilder dataSourceBuilder,
        @Autowired JfkDataService jfkDataService,
        @Autowired JfkPdfRenderer jfkPdfRenderer,
        @Autowired ArchiveService archiveService,
        @Autowired JfkSignatureValueResolver signatures,
        SettingsStore settingsStore
    ) {
        this.statusCodeMsgs = protoService.getConfig().getText().getStatusCodeMsgList();
        this.zoneId = protoService.getConfig().getZoneId();
        this.dataSourceMetas = protoService.getConfig().getJfk().getDataSourcesList();
        this.reportProperties = reportProperties;
        this.resourceLoader = resourceLoader;
        this.templateLoader = templateLoader;
        this.dataSourceBuilder = dataSourceBuilder;
        this.jfkDataService = jfkDataService;
        this.jfkPdfRenderer = jfkPdfRenderer;
        this.archiveService = archiveService;
        this.signatures = signatures;
        this.settingsStore = settingsStore;
    }

    public ReturnCode generate(MonitoringReportRequest request) {
        final CompactReportTemplatePB compactTemplate;
        try {
            compactTemplate = templateLoader.load();
        } catch (IOException e) {
            return reportIoFailure(e);
        }
        return signatures.withCompactSignatures(() -> jfkDataService.getCompactDataSources(
            request, dataSourceBuilder.buildInputs(compactTemplate, request),
            result -> renderAndArchive(compactTemplate, request, result)));
    }

    private ReturnCode renderAndArchive(
        CompactReportTemplatePB compactTemplate, MonitoringReportRequest request,
        DataSourcesResult dataSourceLoadResult
    ) {
        ReturnCode returnCode = dataSourceLoadResult.returnCode();
        if (returnCode.getCode() != StatusCode.OK_VALUE) {
            log.error("Failed to load JFK data source: meta_id={}, code={}, msg={}",
                dataSourceLoadResult.failedMetaId(), returnCode.getCode(), returnCode.getMsg());
            return returnCode;
        }
        try {
            byte[] fontData = loadFontData();
            Path reportPath = Path.of(request.getReportPath());
            BufferedImage logo = compactTemplate.hasLogo() ? loadLogo() : null;
            JfkRenderResult renderResult = jfkPdfRenderer.render(
                compactTemplate.getTemplate(),
                compactTemplate.hasLogo() ? compactTemplate.getLogo() : null,
                logo,
                dataSourceMetas,
                dataSourceLoadResult.dataSources(),
                fontData,
                reportPath
            );
            storeArchive(compactTemplate, request, dataSourceLoadResult.dataSources(),
                reportPath, renderResult.pageCount());
            return returnCode;
        } catch (JfkRenderException e) {
            log.error("Failed to render compact monitoring report: {}", e.getMessage(), e);
            return ReturnCodeUtils.getReturnCode(
                statusCodeMsgs, StatusCode.INVALID_PARAM_VALUE, e.getMessage());
        } catch (IOException e) {
            return reportIoFailure(e);
        }
    }

    private ReturnCode reportIoFailure(IOException e) {
        log.error("Failed to generate compact monitoring report: {}", e.getMessage(), e);
        return ReturnCodeUtils.getReturnCode(
            statusCodeMsgs, StatusCode.INTERNAL_EXCEPTION, e.getMessage());
    }

    private void storeArchive(
        CompactReportTemplatePB compactTemplate,
        MonitoringReportRequest request,
        List<JfkDataSourcePB> dataSources,
        Path reportPath,
        int pageCount
    ) {
        try {
            if (request.getPid() == null || request.getPid() <= 0) {
                log.warn("Skip compact report archive because pid is invalid: {}", request.getPid());
                return;
            }
            LocalDateTime queryMidnightUtc = TimeUtils.getLocalMidnightUtc(request.getQueryStartUtc(), zoneId);
            if (queryMidnightUtc == null) {
                log.warn("Skip compact report archive because queryStartUtc is empty, pid={}", request.getPid());
                return;
            }

            String relativeUrl = archiveService.buildRelativeUrl(
                request.getPid(), Consts.PATIENT_ARCHIVE_TYPE_NURSING_REPORT_COMPACT, queryMidnightUtc, ARCHIVE_NAME);
            LocalDateTime generatedAtUtc = TimeUtils.getNowUtc();
            NursingReportCompactArchivePB archivePb = NursingReportCompactArchivePB.newBuilder()
                .addAllSources(dataSources)
                .setPid(request.getPid())
                .setType(Consts.PATIENT_ARCHIVE_TYPE_NURSING_REPORT_COMPACT)
                .setName(ARCHIVE_NAME)
                .setQueryStartIso8601(TimeUtils.toIso8601String(request.getQueryStartUtc(), "UTC"))
                .setQueryMidnightUtcIso8601(TimeUtils.toIso8601String(queryMidnightUtc, "UTC"))
                .setGeneratedAtIso8601(TimeUtils.toIso8601String(generatedAtUtc, "UTC"))
                .setTemplateId(compactTemplate.getTemplate().getId())
                .setTemplateName(compactTemplate.getTemplate().getName())
                .setRelativeUrl(relativeUrl)
                .build();
            String pbStr = ProtoUtils.encodeNursingReportCompactArchive(archivePb);
            boolean unchanged = archiveService.store(
                request.getPid(), Consts.PATIENT_ARCHIVE_TYPE_NURSING_REPORT_COMPACT, queryMidnightUtc,
                ARCHIVE_NAME, pbStr, pageCount, reportPath);
            log.info(
                "Stored compact report archive, pid={}, queryMidnightUtc={}, pageCount={}, unchanged={}",
                request.getPid(), queryMidnightUtc, pageCount, unchanged
            );
        } catch (Exception e) {
            log.error(
                "Failed to store compact report archive, pid={}, reportPath={}: {}",
                request.getPid(), reportPath, e.getMessage(), e
            );
        }
    }

    private BufferedImage loadLogo() throws IOException {
        String logoB64 = settingsStore.getLogoB64();
        Optional<BufferedImage> configured = JfkImageUtils.decodeImage(logoB64);
        if (configured.isPresent()) return configured.get();
        if (!StrUtils.isBlank(logoB64)) {
            log.warn("无法读取应用 Logo，紧凑报表使用默认 Logo");
        }

        Resource resource = resourceLoader.getResource(DEFAULT_LOGO_PATH);
        try (InputStream input = resource.getInputStream()) {
            BufferedImage defaultLogo = ImageIO.read(input);
            if (defaultLogo == null) throw new IOException("无法读取默认 Logo");
            return defaultLogo;
        }
    }

    private byte[] loadFontData() throws IOException {
        Resource fontResource = resourceLoader.getResource(reportProperties.getCompact().getFont());
        try (InputStream inputStream = fontResource.getInputStream()) {
            return inputStream.readAllBytes();
        }
    }

    private final List<String> statusCodeMsgs;
    private final String zoneId;
    private final List<JfkDataSourceMetaPB> dataSourceMetas;
    private final ReportProperties reportProperties;
    private final ResourceLoader resourceLoader;
    private final CompactReportTemplateLoader templateLoader;
    private final CompactReportDataSourceBuilder dataSourceBuilder;
    private final JfkDataService jfkDataService;
    private final JfkPdfRenderer jfkPdfRenderer;
    private final ArchiveService archiveService;
    private final JfkSignatureValueResolver signatures;
    private final SettingsStore settingsStore;

    private static final String DEFAULT_LOGO_PATH = "classpath:/report_templates/default-logo.png";
    private static final String ARCHIVE_NAME = "nursing_report_compact";
}
