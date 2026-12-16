package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import com.google.protobuf.ByteString;
import lombok.*;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.doctors.*;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.*;
import com.jingyicare.jingyi_icis_engine.entity.nursingrecords.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.entity.patientshifts.*;
import com.jingyicare.jingyi_icis_engine.entity.reports.*;
import com.jingyicare.jingyi_icis_engine.entity.scores.*;
import com.jingyicare.jingyi_icis_engine.entity.tubes.*;
import com.jingyicare.jingyi_icis_engine.entity.users.Account;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisPatient.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeStatusListPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeValueSpecPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.repository.doctors.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.nursingrecords.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientSettingsRepository;
import com.jingyicare.jingyi_icis_engine.repository.patientshifts.*;
import com.jingyicare.jingyi_icis_engine.repository.reports.*;
import com.jingyicare.jingyi_icis_engine.repository.scores.*;
import com.jingyicare.jingyi_icis_engine.repository.tubes.*;
import com.jingyicare.jingyi_icis_engine.repository.users.AccountRepository;
import com.jingyicare.jingyi_icis_engine.service.*;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReader;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceRecordMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStatsCalculator;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStatsService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.*;
import com.jingyicare.jingyi_icis_engine.service.patients.*;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.*;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportDayPlanner.ReportDay;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportDayPlanner.ReportDays;
import com.jingyicare.jingyi_icis_engine.service.reports.common.*;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader.DrainageParam;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeReader;
import com.jingyicare.jingyi_icis_engine.utils.*;

import static com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes.*;

@Component
@Slf4j
public class AnhuiSecondHospitalAh2ReportData implements Ah2ReportDataProvider {
    public AnhuiSecondHospitalAh2ReportData(
        ConfigurableApplicationContext context,
        @Autowired ConfigProtoService protoService,
        @Autowired ReportProperties reportProperties,
        Ah2ReportDayPlanner reportDayPlanner,
        @Autowired PatientReader patientReader,
        @Autowired DeptMonMetaReader deptMonMetaReader,
        @Autowired PatientMonMetaService patientMonMetaService,
        @Autowired BalanceStatsService balanceStatsService,
        @Autowired BalanceRecordMapper balanceMapper,
        @Autowired MedicationIntakeReportReader intakeReports,
        SettingsStore settingsStore,
        @Autowired PatientDrainageReader patientDrainageReader,
        TubeTypeReader tubeTypes,
        @Autowired Ah2NursingReportCacheService ah2ReportCacheService,
        LockExecutor lockExecutor,
        @Autowired PatientMonitoringRecordRepository pmrRepo,
        @Autowired NursingRecordRepository nrRepo,
        @Autowired PatientShiftRecordRepository psrRepo,
        @Autowired PatientScoreRepository psRepo,
        @Autowired VTECapriniScoreRepository vteCapriniScoreRepo,
        @Autowired BgaReader bgaReader,
        @Autowired PatientNursingReportRepository pnrRepo,
        @Autowired PatientTubeRecordRepository ptrRepo,
        @Autowired PatientTubeStatusRecordRepository ptsrRepo,
        @Autowired AccountRepository accountRepo,
        @Autowired PatientSettingsRepository patientSettingsRepository
    ) {
        this.ZONE_ID = protoService.getConfig().getZoneId();
        this.statusCodeMsgs = protoService.getConfig().getText().getStatusCodeMsgList();
        this.settingsStore = settingsStore;
        this.medExeAdminCodes = new HashSet<>(protoService.getConfig().getMedication().getMedExeAdminCodeList());
        this.dietAdminCodes = new HashSet<>(protoService.getConfig().getMedication().getDietAdminCodeList());
        this.GENERATION_LOCK_STALE_MS =
            Math.max(1, reportProperties.getAh2().getGenerationLockStaleMinutes()) * 60L * 1000L;
        MonitoringParamPB colorParamPB = protoService.getConfig().getTube().getTubeSetting()
            .getParamList().stream().filter(p -> p.getCode().equals(Consts.DRAINAGE_TUBE_COLOR_CODE))
            .findFirst().orElse(null);
        if (colorParamPB == null) {
            log.error("Missing tube color param config.");
            LogUtils.flushAndQuit(context);
        }
        this.DRAINAGE_TUBE_COLOR_META = colorParamPB.getValueMeta();
        this.reportDayPlanner = reportDayPlanner;
        this.patientReader = patientReader;
        this.deptMonMetaReader = deptMonMetaReader;
        this.patientMonMetaService = patientMonMetaService;
        this.balanceStatsService = balanceStatsService;
        this.balanceMapper = balanceMapper;
        this.intakeReports = intakeReports;
        this.patientDrainageReader = patientDrainageReader;
        this.tubeTypes = tubeTypes;
        this.ah2ReportCacheService = ah2ReportCacheService;
        this.lockExecutor = lockExecutor;
        this.pmrRepo = pmrRepo;
        this.nrRepo = nrRepo;
        this.psrRepo = psrRepo;
        this.psRepo = psRepo;
        this.vteCapriniScoreRepo = vteCapriniScoreRepo;
        this.bgaReader = bgaReader;
        this.pnrRepo = pnrRepo;
        this.ptrRepo = ptrRepo;
        this.ptsrRepo = ptsrRepo;
        this.accountRepo = accountRepo;
        this.patientSettingsRepository = patientSettingsRepository;

        processingPids = new ConcurrentHashMap<>();
    }

    @Override
    public String variant() {
        return ReportProperties.Ah2.VARIANT_AH2;
    }

    private void loadAccountSignatureMap(Ah2PdfContext ctx) {
        List<Account> accounts = accountRepo.findByIsDeletedFalse();
        accountIdToPk = new HashMap<>();
        ctx.accountSignPicMap = new HashMap<>();
        ctx.signImageCache = new HashMap<>();
        for (Account account : accounts) {
            if (account == null || account.getId() == null) continue;
            accountIdToPk.put(account.getAccountId(), account.getId());
            if (!StrUtils.isBlank(account.getSignPic())) {
                ctx.accountSignPicMap.put(account.getId(), account.getSignPic());
            }
        }
    }

    /*
     * 取数模块
     * collectPageData: 获取分页数据
     *       |--> tryAcquire: 尝试占位（成功返回 true，失败返回 false）
     *       |--> 获取历史数据
     *       |       |--> fetchDailyData: 补齐过期的数据
     *       |                |--> fillCtxForDailyData: 获取班次数据
     *       |                |--> calculateAndStore: 计算并写回整日出入量
     *       |                |--> getPatientData: 获取病人数据
     *       |                |      |--> getBalanceSummary: 生成整日和半日出入量小结
     *       |                |      |--> getNonBalanceMonitoringData + getBalanceMonitoringData: 获取观察项，出入量数据，引流管数据
     *       |                |      |--> getMedExeData: 获取医嘱数据
     *       |                |      |--> getNursingRecords: 获取护理记录
     *       |                |      |--> getPatientScores: 获取护理评分
     *       |                |      |--> getBgaData: 获取血气数据
     *       |                |      |--> getTubeData: 获取管道数据
     *       |                |--> convertToAh2PageData: 转化成 Ah2PageData
     *       |                       |--> createSummaryRowBlock: 创建汇总行
     *       |                       |--> createRowBlock: 创建普通行
     *       |                                |-> setMonitoringItem
     *       |                                |-> setBloodPressure
     *       |                                |-> setMedExeItems
     *       |                                |-> setDrainageTubeItems
     *       |                                |-> setNursingRecords
     *       |                                |-> setNursingSignature  设置签名
     *       |                                |-> setNursingScore
     *       |                                |-> setBgaItems
     *       |                                |-> setTubeData
     *       |--> paginateData: 转化成分页数据，过滤掉无效页
     *       |--> release: 释放占位（务必放在 finally 中调用）
     **/
    public Pair<ReturnCode, List<Ah2PageData>> collectPageData(
        Ah2PdfContext ctx,
        Long pid, String deptId, LocalDateTime queryStartUtc, LocalDateTime queryEndUtc,
        String accountId
    ) {
        log.info(
            "\n\n(debug) AH2 collectPageData start pid={}, deptId={}, queryStartUtc={}, queryEndUtc={}, accountId={}, thread={}",
            pid, deptId, queryStartUtc, queryEndUtc, accountId, Thread.currentThread().getName()
        );
        loadAccountSignatureMap(ctx);

        // 检查参数合法性
        if (pid == null || pid <= 0 || deptId == null || deptId.isEmpty() ||
            queryStartUtc == null || queryEndUtc == null || !queryEndUtc.isAfter(queryStartUtc)
        ) {
            log.error("Invalid parameters.");
            log.info(
                "\n\n(debug) AH2 collectPageData invalid params pid={}, deptId={}, queryStartUtc={}, queryEndUtc={}, accountId={}",
                pid, deptId, queryStartUtc, queryEndUtc, accountId
            );
            return new Pair<>(
                ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.INVALID_PARAM_VALUE), null
            );
        }

        // 尝试占位
        if (!tryAcquire(pid)) {
            log.info(
                "\n\n(debug) AH2 collectPageData busy pid={}, deptId={}, queryStartUtc={}, queryEndUtc={}, accountId={}, inFlight={}",
                pid, deptId, queryStartUtc, queryEndUtc, accountId, getInFlightDebugString(pid)
            );
            return new Pair<>(
                ReturnCodeUtils.getReturnCode(
                    statusCodeMsgs,
                    StatusCode.AH2_NURSING_REPORT_IS_IN_PROGRESS,
                    "(" + lastProcessedAt(pid) + ")"
                ), null
            );
        }

        try {
            // 多日出单期间名单可能改变。整次重试一次，避免拼接两种口径的护理单。
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    return collectPatientPages(
                        ctx, pid, deptId, queryStartUtc, queryEndUtc, accountId);
                } catch (ExclusionsChanged e) {
                    log.info("出单期间药品排除名单变更，deptId={}, pid={}, attempt={}",
                        deptId, pid, attempt + 1);
                }
            }
            return new Pair<>(ReturnCodeUtils.getReturnCode(
                statusCodeMsgs, StatusCode.INTERNAL_EXCEPTION, "药品排除名单已变更，请重新生成护理单"),
                null);
        } finally {
            release(pid);
        }
    }

    private Pair<ReturnCode, List<Ah2PageData>> collectPatientPages(
        Ah2PdfContext ctx, Long pid, String deptId,
        LocalDateTime queryStartUtc, LocalDateTime queryEndUtc, String accountId
    ) {
        // 获取病人信息
        final PatientRecord patientRecord = patientReader.findById(pid).orElse(null);
        if (patientRecord == null) {
            log.error("Patient not found.");
            log.info(
                "\n\n(debug) AH2 collectPageData patient not found pid={}, deptId={}, accountId={}",
                pid, deptId, accountId
            );
            return new Pair<>(
                ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.PATIENT_NOT_FOUND), null
            );
        }
        final LocalDateTime admissionTimeUtc = patientRecord.getAdmissionTime();
        // 本报表从入科日起累计分页，缺少起点时不能构建护理单。
        if (admissionTimeUtc == null) {
            return new Pair<>(ReturnCodeUtils.getReturnCode(
                statusCodeMsgs, StatusCode.INVALID_TIME_FORMAT), null);
        }
        if (queryStartUtc.isBefore(admissionTimeUtc)) queryStartUtc = admissionTimeUtc;
        final LocalDateTime dischargeTimeUtc = patientRecord.getDischargeTime();
        final LocalDateTime nowUtc = TimeUtils.getNowUtc();
        LocalDateTime cutOffUtc = dischargeTimeUtc != null && dischargeTimeUtc.isBefore(nowUtc)
            ? dischargeTimeUtc : nowUtc;
        if (queryEndUtc.isAfter(cutOffUtc)) queryEndUtc = cutOffUtc;
        if (!queryEndUtc.isAfter(admissionTimeUtc)) {
            return new Pair<>(ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK),
                List.of());
        }

        ctx.medOrderGroupSettings = settingsStore.getMedOrderGroupSettingsPB(deptId);
        MedicationRules rules = MedicationRules.from(ctx.medOrderGroupSettings);

        // 读取旧护理单缓存。迁移到 patient_snapshots 时，由缓存服务提供日数据。
        Map<LocalDateTime, PatientNursingReport> cachedReports = new HashMap<>();
        for (PatientNursingReport pnr : pnrRepo.findByPid(pid)) {
            if (pnr.getLastProcessedAt() == null) continue;
            if (pnr.getLatestDataTime() != null &&
                pnr.getLastProcessedAt().isBefore(pnr.getLatestDataTime())
            ) continue;  // 数据不完整，跳过

            cachedReports.put(pnr.getEffectiveTimeMidnight(), pnr);
        }
        ReportDays reportDays;
        try {
            reportDays = reportDayPlanner.plan(deptId, admissionTimeUtc, queryEndUtc,
                cachedReports.keySet());
        } catch (IllegalArgumentException e) {
            log.error("Invalid AH2 report window for deptId={}", deptId, e);
            return new Pair<>(ReturnCodeUtils.getReturnCode(
                statusCodeMsgs, StatusCode.INVALID_PARAM_VALUE), null);
        }
        List<ReportDay> requiredDays = reportDays.requiredDays();
        if (requiredDays.isEmpty()) {
            return new Pair<>(ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK),
                List.of());
        }
        LocalDateTime dailyDataStartMidnightUtc = requiredDays.getFirst().window().dayMidnightUtc();

        long startQueryTimeMillis = System.currentTimeMillis();
        Map<LocalDateTime, Ah2PageData> cachedPages =
            readCachedDays(cachedReports, reportDays, rules, cutOffUtc);
        // 补齐缺失的病人护理单明细
        List<Ah2PageData> dailyDataList = new ArrayList<>();
        for (ReportDay day : requiredDays) {
            LocalDateTime midnightUtc = day.window().dayMidnightUtc();
            setLastProcessedAt(pid, midnightUtc);

            // 获取或补齐护理单数据
            Ah2PageData pageData = cachedPages.get(midnightUtc);
            if (pageData == null) {
                log.info(
                    "\n\n(debug) AH2 dailyData fetch start pid={}, midnightUtc={}",
                    pid, midnightUtc
                );
                Pair<StatusCode, Ah2PageData> pageDataPair = fetchDailyData(
                    ctx, pid, deptId, day, accountId, nowUtc, cutOffUtc, rules
                );
                log.info(
                    "\n\n(debug) AH2 dailyData fetch end pid={}, midnightUtc={}, statusCode={}, hasData={}",
                    pid, midnightUtc, pageDataPair.getFirst(), pageDataPair.getSecond() != null
                );
                StatusCode statusCode = pageDataPair.getFirst() != StatusCode.OK ?
                    pageDataPair.getFirst() :
                    (pageDataPair.getSecond() == null ? StatusCode.INTERNAL_EXCEPTION : StatusCode.OK);
                if (statusCode != StatusCode.OK) {
                    log.info(
                        "\n\n(debug) AH2 dailyData fetch failed pid={}, midnightUtc={}, statusCode={}",
                        pid, midnightUtc, statusCode
                    );
                    return new Pair<>(ReturnCodeUtils.getReturnCode(statusCodeMsgs, statusCode), null);
                }
                // pageData 不可能为 null（前面已判空）
                pageData = pageDataPair.getSecond();
            } else {
                log.info("\n\n(debug) AH2 dailyData cache hit pid={}, midnightUtc={}", pid, midnightUtc);
            }
            dailyDataList.add(pageData);
        }
        long endQueryTimeMillis = System.currentTimeMillis();
        log.info("elasped time for query: {}ms", (endQueryTimeMillis - startQueryTimeMillis));

        int nursingReportStartId = 1;
        PatientSettings settings = patientSettingsRepository.findByPid(pid).orElse(null);
        if (settings != null) {
            PatientReportConfigPB reportCfgPb = ProtoUtils.decodePatientReportConfigPB(settings.getReportCfg());
            if (reportCfgPb != null && reportCfgPb.getNursingReportStartId() > 0) {
                nursingReportStartId = reportCfgPb.getNursingReportStartId();
            }
        }

        final LocalDateTime finalQueryStartUtc = queryStartUtc;
        final LocalDateTime finalQueryEndUtc = queryEndUtc;

        // 先计算“仅查询范围数据”时应返回的页数，用于后续补齐时限制不扩页。
        List<Ah2PageData> queryOnlyPageDataList = paginateData(
            dailyDataList, dailyDataStartMidnightUtc, admissionTimeUtc, ctx.tblCommon.getBodyRows(),
            nursingReportStartId
        );
        int expectedPagesInQueryRange = (int) queryOnlyPageDataList.stream().filter(p -> (
            p.pageStartTs != null && p.pageEndTs != null &&
            !p.pageEndTs.isBefore(finalQueryStartUtc) && !p.pageStartTs.isAfter(finalQueryEndUtc)
        )).count();
        if (expectedPagesInQueryRange == 0) {
            return new Pair<>(ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK),
                List.of());
        }

        // 追加 queryEnd 之后已缓存（patient_nursing_reports）数据：
        // 仅用于填充查询范围最后一页剩余行，不触发 fetchDailyData。
        LocalDateTime lastRequiredRowUtc = queryOnlyPageDataList.getLast().pageEndTs;
        List<LocalDateTime> cachedFutureMidnights = reportDays.cachedDays().keySet().stream()
            .sorted()
            .toList();
        for (LocalDateTime midnightUtc : cachedFutureMidnights) {
            Ah2PageData cachedDailyData = cachedPages.get(midnightUtc);
            if (cachedDailyData == null) continue;
            cachedDailyData.rowBlocks = cachedDailyData.rowBlocks.stream()
                .filter(row -> row.timestamp != null && !row.timestamp.isBefore(lastRequiredRowUtc))
                .toList();
            if (!cachedDailyData.rowBlocks.isEmpty()) {
                dailyDataList.add(cachedDailyData);
            }
        }
        log.info(
            "\n\n(debug) AH2 append cached future dailyData pid={}, futureDays={}, dailyDataTotal={}",
            pid, cachedFutureMidnights.size(), dailyDataList.size()
        );

        // 转化成分页数据，过滤掉无效页
        List<Ah2PageData> pageDataList = paginateData(
            dailyDataList, dailyDataStartMidnightUtc, admissionTimeUtc, ctx.tblCommon.getBodyRows(),
            nursingReportStartId
        );
        int pagesBeforeFilter = pageDataList == null ? 0 : pageDataList.size();
        pageDataList = pageDataList.stream().filter(p -> (
            p.pageStartTs != null && p.pageEndTs != null &&
            !p.pageEndTs.isBefore(finalQueryStartUtc) && !p.pageStartTs.isAfter(finalQueryEndUtc)
        )).toList();
        int pagesAfterFilter = pageDataList == null ? 0 : pageDataList.size();
        if (pageDataList.size() > expectedPagesInQueryRange) {
            pageDataList = new ArrayList<>(pageDataList.subList(0, expectedPagesInQueryRange));
        }
        int pagesAfterLimit = pageDataList == null ? 0 : pageDataList.size();
        log.info(
            "\n\n(debug) AH2 paginate result pid={}, pagesBeforeFilter={}, pagesAfterFilter={}, pagesAfterLimit={}, expectedPagesInQueryRange={}, queryStartUtc={}, queryEndUtc={}",
            pid, pagesBeforeFilter, pagesAfterFilter, pagesAfterLimit, expectedPagesInQueryRange,
            finalQueryStartUtc, finalQueryEndUtc
        );
        log.info(
            "\n\n(debug) AH2 collectPageData end pid={}, pages={}",
            pid, pageDataList == null ? 0 : pageDataList.size()
        );

        return new Pair<>(ReturnCodeUtils.getReturnCode(statusCodeMsgs, StatusCode.OK), pageDataList);
    }

    // 尝试占位（成功返回 true，失败返回 false）
    private boolean tryAcquire(long pid) {
        cleanupStale();
        var prev = processingPids.putIfAbsent(pid, new PidInFlight());
        if (prev == null) {
            log.info("\n\n(debug) AH2 report acquire ok pid={}, inFlightSize={}", pid, processingPids.size());
            return true;
        }
        long ageMs = System.currentTimeMillis() - prev.startedAt;
        log.info(
            "\n\n(debug) AH2 report acquire busy pid={}, startedAt={}, lastProgressAtUtc={}, ageMs={}, inFlightSize={}",
            pid, new Date(prev.startedAt), prev.lastProgressAt, ageMs, processingPids.size()
        );
        return false;
    }

    // 释放占位（务必放在 finally 中调用）
    private void release(long pid) {
        PidInFlight removed = processingPids.remove(pid);
        if (removed == null) {
            log.info("\n\n(debug) AH2 report release pid={}, removed=false, inFlightSize={}", pid, processingPids.size());
            return;
        }
        long ageMs = System.currentTimeMillis() - removed.startedAt;
        log.info(
            "\n\n(debug) AH2 report release pid={}, removed=true, startedAt={}, lastProgressAtUtc={}, ageMs={}, inFlightSize={}",
            pid, new Date(removed.startedAt), removed.lastProgressAt, ageMs, processingPids.size()
        );
    }

    // 返回最后处理时间的本地化字符串（失败返回 ""）
    private String lastProcessedAt(long pid) {
        cleanupStale();
        var inFlight = processingPids.get(pid);
        if (inFlight == null) return "";
        LocalDateTime nowLocal = TimeUtils.getLocalDateTimeFromUtc(inFlight.lastProgressAt, ZONE_ID);
        if (nowLocal == null) return "";
        return TimeUtils.getYearMonthDay(nowLocal);
    }

    // 更新最后处理时间（务必在处理过程中定期调用）
    private void setLastProcessedAt(long pid, LocalDateTime timeUtc) {
        var inFlight = processingPids.get(pid);
        if (inFlight != null) {
            LocalDateTime prev = inFlight.lastProgressAt;
            inFlight.lastProgressAt = timeUtc;
            log.info(
                "\n\n(debug) AH2 report progress pid={}, prevLastProgressAtUtc={}, newLastProgressAtUtc={}",
                pid, prev, timeUtc
            );
        } else {
            log.info(
                "\n\n(debug) AH2 report progress update missed pid={}, newLastProgressAtUtc={}, reason=not-in-flight",
                pid, timeUtc
            );
        }
    }


    // 简单的陈旧清理，避免服务异常中断后卡死
    private void cleanupStale() {
        long now = System.currentTimeMillis();
        processingPids.forEach((k, v) -> {
            if (now - v.startedAt > GENERATION_LOCK_STALE_MS) {
                boolean removed = processingPids.remove(k, v);
                if (removed) {
                    long ageMs = now - v.startedAt;
                    log.info(
                        "\n\n(debug) AH2 report cleanupStale removed pid={}, startedAt={}, lastProgressAtUtc={}, ageMs={}, staleMs={}",
                        k, new Date(v.startedAt), v.lastProgressAt, ageMs, GENERATION_LOCK_STALE_MS
                    );
                }
            }
        });
    }

    private String getInFlightDebugString(long pid) {
        var inFlight = processingPids.get(pid);
        if (inFlight == null) return "null";
        long ageMs = System.currentTimeMillis() - inFlight.startedAt;
        return "startedAt=" + new Date(inFlight.startedAt)
            + ", lastProgressAtUtc=" + inFlight.lastProgressAt
            + ", ageMs=" + ageMs;
    }
    private Long getAccountPk(String accountId) {
        if (StrUtils.isBlank(accountId)) return null;
        if (accountIdToPk != null && accountIdToPk.containsKey(accountId)) {
            return accountIdToPk.get(accountId);
        }
        try {
            return Long.parseLong(accountId);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Data
    private static class DrainageTubeData {
        public DrainageTubeData(String code, String name) {
            this.code = code;
            this.tubeName = name;
        }
        public String code;      // 引流管观察项编码
        public String tubeName;  // 引流管名称
        public String volume;  // 引流量
        public String color;  // 引流颜色
    }

    private static class PatientData {
        public PatientData(LocalDateTime effectiveTime) {
            this.effectiveTime = effectiveTime;
            this.summaryTitle = "s";
            this.summary = new ArrayList<>();
            this.mpKvMap = new HashMap<>();
            this.medExeList = new ArrayList<>();
            this.dietExeList = new ArrayList<>();
            this.drainageTubeMap = new HashMap<>();
            this.nursingRecords = new ArrayList<>();
            this.nursingScores = new HashMap<>();
            this.tubeDataMap = new HashMap<>();
        }

        public LocalDateTime effectiveTime;

        public String summaryTitle;  // "小计"(半日) 或 "总计"(全天)
        public List<BalanceGroupSummaryPB> summary;

        // 观察项：
        Map<String, GenericValuePB> mpKvMap;  // 包含意识、体温、血压、每小时入量、每小时出量等。** 注意：hourly_intake/hourly_output 8:00代表8:00-9:00, 在报表中显示为 9:00

        // 执行用药
        List<MedExeRecordSummaryPB> medExeList;

        // 饮食/鼻饲
        List<MedExeRecordSummaryPB> dietExeList;

        // 引流管(名&量&色)
        Map<String/*tube_monitoring_param_code*/, DrainageTubeData> drainageTubeMap;

        // 护理记录
        List<Pair<String/*content*/, Long/*nurseAccountId*/>> nursingRecords;

        // 护理评分
        Map<String/*scoreCode*/, String/*scoreValue*/> nursingScores;

        // 管道
        Map<String/*tubeName*/, Map<String, String>> tubeDataMap;

        // BGA
        Map<String, String> bgaCells = Map.of();  // 当前分钟选中的单份血气

    }

    static boolean matchesDosePrecision(Ah2PageDataPB pageData, int doseDecimalPlaces) {
        if (pageData.hasDoseDecimalPlaces()
            && pageData.getDoseDecimalPlaces() == doseDecimalPlaces) {
            return true;
        }
        // 旧缓存已经保存格式化后的文字。没有用药或鼻饲入量的日期仍可直接复用。
        return pageData.getRowBlocksList().stream()
            .flatMap(row -> row.getWrappedLinesByParamList().stream())
            .noneMatch(column -> AH2P_MEDICATION_ML.equals(column.getCode())
                || AH2P_NASOGASTRIC_ML.equals(column.getCode()));
    }

    private static final class ExclusionsChanged extends RuntimeException {}

    // 同次出单按同一份科室规则校验缓存、计算入量和写入缓存。
    private record MedicationRules(
        int doseDecimalPlaces, BalanceExclusions exclusions, ByteString digest
    ) {
        static MedicationRules from(MedOrderGroupSettingsPB settings) {
            BalanceExclusions exclusions = BalanceExclusions.from(settings);
            return new MedicationRules(Math.max(0, settings.getDoseDecimalPlaces()), exclusions,
                exclusionsDigest(exclusions));
        }
    }

    static ByteString exclusionsDigest(BalanceExclusions exclusions) {
        // 只编码排序后的有效药名，PB 的长度前缀可区分不同药名组合。空名单也生成摘要。
        List<String> sorted = exclusions.names().stream().sorted().toList();
        byte[] names = MedOrderGroupSettingsPB.newBuilder()
            .addAllMedicationNamesExcludedFromBalanceIn(sorted)
            .build().toByteArray();
        try {
            return ByteString.copyFrom(MessageDigest.getInstance("SHA-256").digest(names));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法计算用药排除名单摘要", e);
        }
    }

    /** 本次正文和补页一起核对状态名称。仅批量查询仍有机会命中的缓存所引用的定义。 */
    private Map<LocalDateTime, Ah2PageData> readCachedDays(
        Map<LocalDateTime, PatientNursingReport> reports, ReportDays days, MedicationRules rules,
        LocalDateTime cutOffUtc
    ) {
        if (reports.isEmpty()) return Map.of();
        Map<LocalDateTime, Ah2PageDataPB> candidates = new HashMap<>();
        Set<Integer> ids = new HashSet<>();
        List<ReportDay> windows = new ArrayList<>(days.requiredDays());
        windows.addAll(days.cachedDays().values());
        for (ReportDay day : windows) {
            LocalDateTime midnight = day.window().dayMidnightUtc();
            PatientNursingReport report = reports.get(midnight);
            if (report == null) continue;
            Ah2PageDataPB data = ProtoUtils.decodeAh2PageData(report.getDataPb());
            if (data == null || !matchesReportDay(data, day)
                || !data.getBalanceExclusionsSha256().equals(rules.digest())
                || !matchesDosePrecision(data, rules.doseDecimalPlaces())) continue;
            // 旧页若在正文结束前生成，可能过滤了当时还未生效的维护，首次读取时重算。
            if (!data.hasNextTubeTimeUtcIso8601()) {
                if (report.getLastProcessedAt().isBefore(day.rowEndUtc())) continue;
            } else if (!data.getNextTubeTimeUtcIso8601().isEmpty()) {
                LocalDateTime next = TimeUtils.fromIso8601String(
                    data.getNextTubeTimeUtcIso8601(), "UTC");
                if (next == null || !next.isAfter(cutOffUtc)) continue;
            }
            // 旧页没有状态依赖或血气分组信息时，仅重算已包含相应单元格的页。
            if ((!data.hasTubeStatusNames() || !data.getBgaRowsByRecord())
                && data.getRowBlocksList().stream()
                    .flatMap(row -> row.getWrappedLinesByParamList().stream())
                    .anyMatch(cell -> (!data.hasTubeStatusNames()
                        && cell.getCode().startsWith("AH2P_TUBE_"))
                        || (!data.getBgaRowsByRecord()
                        && cell.getCode().startsWith("AH2P_BGA_")))) continue;
            for (TubeValueSpecPB spec : data.getTubeStatusNames().getStatusList()) {
                ids.add(spec.getId());
            }
            candidates.put(midnight, data);
        }
        Map<Integer, String> names = tubeTypes.statusNamesIncludingDeleted(ids);
        Map<LocalDateTime, Ah2PageData> result = new HashMap<>();
        candidates.forEach((midnight, data) -> {
            if (data.getTubeStatusNames().getStatusList().stream()
                .anyMatch(spec -> !spec.getName().equals(names.get(spec.getId())))) return;
            Ah2PageData page = new Ah2PageData();
            page.fromProto(data);
            result.put(midnight, page);
        });
        return result;
    }

    private boolean matchesReportDay(Ah2PageDataPB data, ReportDay day) {
        return data.getBalanceStartUtcIso8601().equals(cacheTime(day.window().balanceStartUtc()))
            && data.getBalanceEndUtcIso8601().equals(cacheTime(day.window().balanceEndUtc()))
            && data.getBalanceHalfDayEndUtcIso8601().equals(cacheTime(day.halfDayEndUtc()))
            && data.getRowStartUtcIso8601().equals(cacheTime(day.rowStartUtc()));
    }

    private String cacheTime(LocalDateTime time) {
        return TimeUtils.toIso8601String(time, "UTC");
    }

    private Pair<StatusCode, Ah2PageData> fetchDailyData(
        Ah2PdfContext ctx,
        long pid, String deptId, ReportDay day,
        String accountId, LocalDateTime nowUtc, LocalDateTime cutOffUtc,
        MedicationRules rules
    ) {
        StatsDayWindow window = day.window();
        log.info(
            "\n\n(debug) AH2 fetchDailyData start pid={}, deptId={}, midnightUtc={}, shiftStartUtc={}, shiftEndUtc={}, accountId={}, nowUtc={}",
            pid, deptId, window.dayMidnightUtc(), window.balanceStartUtc(), window.balanceEndUtc(),
            accountId, nowUtc
        );
        // 获取观察项元数据
        ctx.mpMap = deptMonMetaReader.getMonitoringParams(deptId);
        if (ctx.mpMap == null || ctx.mpMap.isEmpty()) {
            log.error("No monitoring params configured for deptId=" + deptId);
            return new Pair<>(StatusCode.MONITORING_PARAM_CODE_NOT_EXIST, null);
        }
        ctx.mpVmMap = new HashMap<>();
        for (Map.Entry<String, MonitoringParamPB> entry : ctx.mpMap.entrySet()) {
            if (entry.getValue() != null && entry.getValue().getValueMeta() != null) {
                ctx.mpVmMap.put(entry.getKey(), entry.getValue().getValueMeta());
            }
        }

        // 仅在缓存未命中时准备当天布局，分组事务完成后再写统计及护理单缓存。
        fillCtxForDailyData(ctx, pid, recordsStartUtc(day), day.rowEndUtc());
        BalanceQuery query = BalanceQuery.forMedicationStatsDay(pid, deptId, accountId, window);
        PatientMonMetaService.BalanceGroups groups =
            patientMonMetaService.loadBalanceGroups(query, query.readRange());
        return lockExecutor.execute(MonitoringRecordLocks.balance(query), () -> {
            // 等待患者锁期间，其他请求可能已经按新名单刷新统计，禁止用旧口径覆盖。
            BalanceExclusions current = BalanceExclusions.from(
                settingsStore.getMedOrderGroupSettingsPB(deptId));
            if (!current.equals(rules.exclusions())) throw new ExclusionsChanged();
            BalanceStats full = balanceStatsService.calculateAndStore(
                query, groups, rules.exclusions());
            return new Pair<>(StatusCode.OK, generateDailyData(
                ctx, pid, deptId, day, nowUtc, cutOffUtc, full, rules));
        });
    }

    private Ah2PageData generateDailyData(
        Ah2PdfContext ctx, long pid, String deptId, ReportDay day,
        LocalDateTime nowUtc, LocalDateTime cutOffUtc, BalanceStats full,
        MedicationRules rules
    ) {
        LocalDateTime midnightUtc = day.window().dayMidnightUtc();
        Map<LocalDateTime, PatientData> patientDataMap = new HashMap<>();
        TubeDependencies tubes = getPatientData(
            ctx, pid, deptId, day, nowUtc, cutOffUtc, full, patientDataMap);
        Set<LocalDateTime> patientDataToDelete = new HashSet<>();
        for (LocalDateTime effectiveTime : patientDataMap.keySet()) {
            if (effectiveTime.isAfter(cutOffUtc)) {
                patientDataToDelete.add(effectiveTime);
            }
        }
        for (LocalDateTime effectiveTime : patientDataToDelete) {
            patientDataMap.remove(effectiveTime);
        }

        Ah2PageData ah2PageData = convertToAh2PageData(ctx, patientDataMap, cutOffUtc);
        Ah2PageDataPB ah2PageDataPb = ah2PageData.toProto().toBuilder()
            .setBgaRowsByRecord(true)
            .setTubeStatusNames(tubes.names())
            .setNextTubeTimeUtcIso8601(TimeUtils.toIso8601StringWithNanos(tubes.nextUtc(), "UTC"))
            .setDoseDecimalPlaces(rules.doseDecimalPlaces())
            .setBalanceExclusionsSha256(rules.digest())
            .setBalanceStartUtcIso8601(cacheTime(day.window().balanceStartUtc()))
            .setBalanceEndUtcIso8601(cacheTime(day.window().balanceEndUtc()))
            .setBalanceHalfDayEndUtcIso8601(cacheTime(day.halfDayEndUtc()))
            .setRowStartUtcIso8601(cacheTime(day.rowStartUtc()))
            .build();
        ah2ReportCacheService.updateLastProcessedAt(
            pid, midnightUtc, ah2PageDataPb, TimeUtils.getNowUtc());
        log.info(
            "\n\n(debug) AH2 fetchDailyData end pid={}, midnightUtc={}, patientDataCount={}, cutOffUtc={}",
            pid, midnightUtc, patientDataMap.size(), cutOffUtc
        );

        return ah2PageData;
    }

    private TubeDependencies getPatientData(
        Ah2PdfContext ctx, long pid, String deptId, ReportDay day,
        LocalDateTime nowUtc, LocalDateTime cutOffUtc, BalanceStats full,
        /* OUT */ Map<LocalDateTime, PatientData> patientDataMap
    ) {
        LocalDateTime shiftStartUtc = day.rowStartUtc();
        LocalDateTime shiftEndUtc = day.rowEndUtc();
        // 填写整日和半日小结
        getBalanceSummary(ctx, day, full, patientDataMap);

        // 获取观察项
        List<PatientMonitoringRecord> mpRecords = pmrRepo.findByPidAndEffectiveTimeRange(
            pid, recordsStartUtc(day), shiftEndUtc.plusMinutes(1)
        );
        getNonBalanceMonitoringData(ctx, pid, shiftStartUtc, shiftEndUtc, patientDataMap, mpRecords);
        getBalanceMonitoringData(ctx, pid, day, patientDataMap, mpRecords);

        // 获取医嘱数据
        getMedExeData(pid, deptId, shiftStartUtc, shiftEndUtc, nowUtc,
            ctx.medOrderGroupSettings, patientDataMap);

        // 获取护理记录
        getNursingRecords(ctx, pid, shiftStartUtc, shiftEndUtc, patientDataMap);

        // 获取护理评分
        getPatientScores(pid, shiftStartUtc, shiftEndUtc, patientDataMap);

        // 先限制可见时间，再按分钟选报告，避免尚未到时的结果挤掉可见报告。
        LocalDateTime bgaEnd = shiftEndUtc.isBefore(cutOffUtc) ? shiftEndUtc : cutOffUtc;
        getBgaData(ctx, pid, shiftStartUtc, bgaEnd, patientDataMap);

        // 获取管道数据
        return getTubeData(pid, shiftStartUtc, shiftEndUtc, cutOffUtc, patientDataMap);
    }

    private LocalDateTime recordsStartUtc(ReportDay day) {
        LocalDateTime balanceStartUtc = day.window().balanceStartUtc();
        return day.rowStartUtc().isBefore(balanceStartUtc) ? day.rowStartUtc() : balanceStartUtc;
    }

    private void fillCtxForDailyData(
        Ah2PdfContext ctx, long pid, LocalDateTime shiftStartUtc, LocalDateTime shiftEndUtc
    ) {
        List<PatientShiftRecord> shiftRecords = psrRepo.findByPidAndOverlappingTimeRange(
            pid, shiftStartUtc, shiftEndUtc
        );
        ctx.shiftNurses = new ArrayList<>();
        for (PatientShiftRecord psr : shiftRecords) {
            Long nurseAccountId = getAccountPk(psr.getShiftNurseId());
            LocalDateTime start = psr.getShiftStart();
            LocalDateTime end = psr.getShiftEnd();
            if (nurseAccountId == null || start == null || end == null) continue;
            ctx.shiftNurses.add(new Pair<>(new Pair<>(start, end), nurseAccountId));
        }
    }

    private void getBalanceSummary(
        Ah2PdfContext ctx, ReportDay day, BalanceStats full,
        /* OUT */ Map<LocalDateTime, PatientData> patientDataMap
    ) {
        LocalDateTime shiftEndUtc = day.window().balanceEndUtc();

        // 统计天数据
        List<BalanceGroupSummaryPB> balanceGroupList =
            balanceMapper.toSummaries(full, ctx.mpMap);
        if (balanceGroupList == null || balanceGroupList.isEmpty()) {
            log.info("No balance group summary.");
            return;
        }
        PatientData patientData = patientDataMap.computeIfAbsent(
            shiftEndUtc, k -> new PatientData(shiftEndUtc)
        );
        patientData.summaryTitle = Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY;
        patientData.summary = balanceGroupList;

        // 统计半天数据
        LocalDateTime halfDayEndUtc = day.halfDayEndUtc();
        if (!halfDayEndUtc.isBefore(shiftEndUtc)) return;
        BalanceStats half = BalanceStatsCalculator.aggregate(full.input().until(halfDayEndUtc));
        List<BalanceGroupSummaryPB> halfDayBalanceGroupList =
            balanceMapper.toSummaries(half, ctx.mpMap);
        if (halfDayBalanceGroupList == null || halfDayBalanceGroupList.isEmpty()) {
            log.info("No half-day balance group summary.");
            return;
        }
        PatientData halfDayPatientData = patientDataMap.computeIfAbsent(
            halfDayEndUtc, k -> new PatientData(halfDayEndUtc)
        );
        halfDayPatientData.summaryTitle = Consts.REPORT_TEMPLATE_AH2_HALF_DAY_SUMMARY;
        halfDayPatientData.summary = halfDayBalanceGroupList;
    }

    private void getNonBalanceMonitoringData(
        Ah2PdfContext ctx, Long pid, LocalDateTime shiftStartUtc, LocalDateTime shiftEndUtc,
        Map<LocalDateTime, PatientData> patientDataMap, List<PatientMonitoringRecord> mpRecords
    ) {
        for (PatientMonitoringRecord pmr : mpRecords) {
            String paramCode = pmr.getMonitoringParamCode();
            MonitoringParamPB mpPb = ctx.mpMap.get(paramCode);
            if (mpPb == null) continue;
            // 过滤掉 出入量 相关的参数
            if (mpPb.getBalanceType() == MonEnums.BALANCE_TYPE_IN ||
                mpPb.getBalanceType() == MonEnums.BALANCE_TYPE_OUT ||
                mpPb.getBalanceType() == MonEnums.BALANCE_TYPE_NET
            ) continue;

            LocalDateTime effectiveTime = pmr.getEffectiveTime();
            if (effectiveTime == null) continue;
            // 非出入量记录包含当天结束整点。
            if (!effectiveTime.isAfter(shiftStartUtc) || effectiveTime.isAfter(shiftEndUtc)) {
                continue;
            }
            MonitoringValuePB mvPb = ProtoUtils.decodeMonitoringValue(pmr.getParamValue());
            if (effectiveTime == null || mvPb == null) {
                log.warn("Invalid monitoring record: {}", pmr.getId());
                continue;
            }

            PatientData patientData = patientDataMap.computeIfAbsent(
                effectiveTime, k -> new PatientData(effectiveTime)
            );
            patientData.mpKvMap.put(paramCode, mvPb.getValue());
        }
    }

    private void getBalanceMonitoringData(
        Ah2PdfContext ctx, Long pid, ReportDay day,
        Map<LocalDateTime, PatientData> patientDataMap, List<PatientMonitoringRecord> mpRecords
    ) {
        // 提取每小时入量、每小时出量、每小时尿量
        List<Pair<LocalDateTime, GenericValuePB>> hourlyIntakeList = new ArrayList<>();
        List<Pair<LocalDateTime, GenericValuePB>> hourlyOutputList = new ArrayList<>();
        List<Pair<LocalDateTime, GenericValuePB>> urineOutputList = new ArrayList<>();
        // 提取引流管数据
        Map<String, String> tubeCodeNameMap = new HashMap<>();
        List<DrainageParam> drainageParams =
            patientDrainageReader.listParams(pid, day.rowStartUtc(), day.rowEndUtc());
        for (DrainageParam param : drainageParams) {
            tubeCodeNameMap.put(param.paramCode(), param.tubeName());
        }

        for (PatientMonitoringRecord pmr : mpRecords) {
            String paramCode = pmr.getMonitoringParamCode();
            MonitoringParamPB mpPb = ctx.mpMap.get(paramCode);
            if (mpPb == null) continue;
            // 过滤掉 非出入量 相关的参数
            if (mpPb.getBalanceType() != MonEnums.BALANCE_TYPE_IN &&
                mpPb.getBalanceType() != MonEnums.BALANCE_TYPE_OUT &&
                mpPb.getBalanceType() != MonEnums.BALANCE_TYPE_NET
            ) continue;

            LocalDateTime effectiveTime = pmr.getEffectiveTime();
            if (effectiveTime == null) continue;
            if (effectiveTime.getMinute() != 0 && effectiveTime.getSecond() != 0 &&
                effectiveTime.getNano() != 0
            ) {
                log.warn("Non-hourly balance effective time: {}", effectiveTime);
                continue;
            }
            // 出入量记录不包含结束整点，明细显示在记录所在小时的末尾。
            if (!effectiveTime.isBefore(day.rowEndUtc())) continue;

            MonitoringValuePB mvPb = ProtoUtils.decodeMonitoringValue(pmr.getParamValue());
            if (mvPb == null) {
                log.warn("Invalid monitoring record: {}", pmr.getId());
                continue;
            }

            ///////////////////////////////////////////////////////////////////
            // 出入量/尿量：循环结束后统计（算累计值）
            if (paramCode.equals(MP_HOURLY_INTAKE)) {
                hourlyIntakeList.add(new Pair<>(effectiveTime, mvPb.getValue()));
                continue;
            }
            if (paramCode.equals(MP_HOURLY_OUTPUT)) {
                hourlyOutputList.add(new Pair<>(effectiveTime, mvPb.getValue()));
                continue;
            }
            if (paramCode.equals(MP_URINE_OUTPUT)) {
                urineOutputList.add(new Pair<>(effectiveTime, mvPb.getValue()));
                continue;
            }

            ///////////////////////////////////////////////////////////////////
            // 设置病人观察项数据
            if (effectiveTime.isBefore(day.rowStartUtc())) continue;
            LocalDateTime balanceTime = effectiveTime.plusHours(1);
            PatientData patientData = patientDataMap.computeIfAbsent(
                balanceTime, k -> new PatientData(balanceTime)
            );
            patientData.mpKvMap.put(paramCode, mvPb.getValue());

            ///////////////////////////////////////////////////////////////////
            // 其他出量：非尿/胃/大便/超滤 出量 + 引流管
            String tubeParamCode = null;
            String tubeName = null;
            String tubeVol = null;
            String tubeColor = null;
            if (paramCode.endsWith("_" + Consts.DRAINAGE_TUBE_COLOR_CODE)) { // 引流管颜色编码
                tubeParamCode = paramCode.substring(0,
                    paramCode.length() - Consts.DRAINAGE_TUBE_COLOR_CODE.length() - 1);
                tubeName = tubeCodeNameMap.get(tubeParamCode);
                if (tubeName == null) continue;  // 非法引流管颜色编码;
                String rawTubeColor = ValueMetaUtils.extractAndFormatParamValue(
                    mvPb.getValue(), DRAINAGE_TUBE_COLOR_META);
                if (rawTubeColor.equals("血性")) {
                    tubeColor = "1";
                } else if (rawTubeColor.equals("褐色")) {
                    tubeColor = "2";
                } else if (rawTubeColor.equals("黄色")) {
                    tubeColor = "3";
                }
                if (StrUtils.isBlank(tubeColor)) continue;
            } else if (tubeCodeNameMap.containsKey(paramCode)) { // 引流管出量
                tubeParamCode = paramCode;
                tubeName = tubeCodeNameMap.get(tubeParamCode);
                if (tubeName == null) continue;  // 非法引流管编码;
                ValueMetaPB vmPb = ctx.mpVmMap.get(paramCode);
                if (vmPb == null) continue;  // 非法引流管编码;
                tubeVol = ValueMetaUtils.extractAndFormatParamValue(mvPb.getValue(), vmPb);
                if (StrUtils.isBlank(tubeVol)) continue;
            } else {  // 其他与引流管放在一起的出量：非 尿/胃/大便/超滤 出量
                if (mpPb.getBalanceType() != MonEnums.BALANCE_TYPE_OUT ||
                    paramCode.equals(MP_URINE_OUTPUT) ||
                    paramCode.equals(MP_GASTRIC_FLUID_VOLUME) ||
                    paramCode.equals(MP_STOOL_VOLUME) ||
                    paramCode.equals(MP_CRRT_UF)
                ) {
                    continue;
                }
                tubeParamCode = paramCode;
                tubeName = mpPb.getName();
                tubeVol = ValueMetaUtils.extractAndFormatParamValue(
                    mvPb.getValue(), mpPb.getValueMeta());
                if (StrUtils.isBlank(tubeVol)) continue;
            }
            final String tubeParamCodeF = tubeParamCode;  // lambda中必须用final
            final String tubeNameF = tubeName;
            DrainageTubeData tubeData = patientData.drainageTubeMap.computeIfAbsent(
                tubeParamCode, k -> new DrainageTubeData(tubeParamCodeF, tubeNameF)
            );
            if (tubeColor != null) tubeData.color = tubeColor;
            if (tubeVol != null ) tubeData.volume = tubeVol;
        }

        processHourlySeries(
            hourlyIntakeList, ctx.mpVmMap.get(MP_HOURLY_INTAKE),
            MP_HOURLY_INTAKE, MP_ACCU_INTAKE, day, patientDataMap
        );
        processHourlySeries(
            hourlyOutputList, ctx.mpVmMap.get(MP_HOURLY_OUTPUT),
            MP_HOURLY_OUTPUT, MP_ACCU_OUTPUT, day, patientDataMap
        );
        processHourlySeries(
            urineOutputList, ctx.mpVmMap.get(MP_URINE_OUTPUT),
            MP_URINE_OUTPUT, MP_ACCU_URINE_OUTPUT, day, patientDataMap
        );
    }

    private void processHourlySeries(
        List<Pair<LocalDateTime, GenericValuePB>> series,
        ValueMetaPB meta, String hourlyMpCode, String accuMpCode, ReportDay day,
        Map<LocalDateTime, PatientData> patientDataMap
    ) {
        if (meta == null || series == null) {
            log.warn("Invalid input to processHourlySeries: hourlyMpCode={}", hourlyMpCode);
            return;
        }
        if (series.isEmpty()) return;

        GenericValuePB acc = ValueMetaUtils.getDefaultValue(meta);
        series.sort(Comparator.comparing(Pair::getFirst));
        for (Pair<LocalDateTime, GenericValuePB> pair : series) {
            LocalDateTime effectiveTime = pair.getFirst();
            GenericValuePB value = pair.getSecond();
            if (effectiveTime == null || value == null) continue;

            // 重叠小时只累计，空档小时只展示已有的单小时值。
            boolean inStatsDay = !effectiveTime.isBefore(day.window().balanceStartUtc());
            if (inStatsDay) acc = ValueMetaUtils.addGenericValue(acc, value, meta);
            if (effectiveTime.isBefore(day.rowStartUtc())) continue;

            LocalDateTime time = effectiveTime.plusHours(1);
            PatientData patientData = patientDataMap.computeIfAbsent(
                time, k -> new PatientData(time)
            );
            patientData.mpKvMap.put(hourlyMpCode, value);
            if (inStatsDay) patientData.mpKvMap.put(accuMpCode, acc);
        }
    }

    private void getMedExeData(
        Long pid, String deptId, LocalDateTime startUtc, LocalDateTime endUtc,
        LocalDateTime calcTimeUtc, MedOrderGroupSettingsPB settings,
        /* OUT */ Map<LocalDateTime, PatientData> patientDataMap
    ) {
        for (MedExeRecordSummaryPB exeSum : intakeReports.generateMedExeRecordSummaryList(
            pid, deptId, startUtc, endUtc, calcTimeUtc, false/*useOverlapWindow*/, settings
        )) {
            LocalDateTime effectiveTime = TimeUtils.fromIso8601String(
                exeSum.getStartTimeIso8601(), "UTC");
            if (effectiveTime == null) continue;

            PatientData patientData = patientDataMap.computeIfAbsent(
                effectiveTime, k -> new PatientData(effectiveTime)
            );
            if (medExeAdminCodes.isEmpty() && !dietAdminCodes.contains(exeSum.getAdminCode()) ||
                medExeAdminCodes.contains(exeSum.getAdminCode())
            ) {
                patientData.medExeList.add(exeSum);
            }
            if (dietAdminCodes.contains(exeSum.getAdminCode())) {
                patientData.dietExeList.add(exeSum);
            }
        }
    }

    private void getNursingRecords(
        Ah2PdfContext ctx,
        Long pid, LocalDateTime startUtc, LocalDateTime endUtc,
        Map<LocalDateTime, PatientData> patientDataMap
    ) {
        List<NursingRecord> records = nrRepo.findByPatientIdAndEffectiveTimeBetweenAndIsDeletedFalse(
            pid, startUtc.plusMinutes(1), endUtc
        );

        // 按时间分组
        Map<LocalDateTime, List<NursingRecord>> recordsMap = new HashMap<>();
        for (NursingRecord record : records) {
            if (record.getEffectiveTime() == null || StrUtils.isBlank(record.getContent())) continue;
            LocalDateTime effectiveTime = record.getEffectiveTime();
            List<NursingRecord> recList = recordsMap.computeIfAbsent(
                effectiveTime, k -> new ArrayList<>()
            );
            recList.add(record);
        }

        // 填充PatientData
        for (Map.Entry<LocalDateTime, List<NursingRecord>> entry : recordsMap.entrySet()) {
            LocalDateTime effectiveTime = entry.getKey();
            List<NursingRecord> recList = entry.getValue();
            if (recList == null || recList.isEmpty()) continue;
            recList.sort(Comparator.comparing(NursingRecord::getId));

            PatientData patientData = patientDataMap.computeIfAbsent(
                effectiveTime, k -> new PatientData(effectiveTime)
            );
            for (NursingRecord record : recList) {
                // Long nurseAccountId = getAccountPk(record.getCreatedBy());
                Long nurseAccountId = StrUtils.parseLongOrDefault(getShiftNurseIdStr(ctx, effectiveTime), 0);
                patientData.nursingRecords.add(new Pair<>(
                    record.getContent(), nurseAccountId
                ));
            }
        }
    }

    private void getPatientScores(
        Long pid, LocalDateTime startUtc, LocalDateTime endUtc,
        Map<LocalDateTime, PatientData> patientDataMap
    ) {
        List<PatientScore> scores = psRepo.findByPidAndEffectiveTimeBetweenAndIsDeletedFalse(
            pid, startUtc.plusMinutes(1), endUtc
        );

        // 按时间分组
        Map<LocalDateTime, Map<String/*scoreGroupCode*/, String/*scoreStr*/>> scoreMap = new HashMap<>();
        for (PatientScore score : scores) {
            if (score.getEffectiveTime() == null || StrUtils.isBlank(score.getScoreGroupCode()) ||
                StrUtils.isBlank(score.getScoreStr())
            ) continue;
            LocalDateTime effectiveTime = score.getEffectiveTime();
            Map<String, String> scMap = scoreMap.computeIfAbsent(
                effectiveTime, k -> new HashMap<>()
            );
            String scoreStr = score.getScoreStr().endsWith("分") ?
                score.getScoreStr().substring(0, score.getScoreStr().length() - 1) :
                score.getScoreStr();
            scMap.put(score.getScoreGroupCode(), scoreStr);
        }

        // List<VTECapriniScore> vteScores = vteCapriniScoreRepo.findByPidAndScoreTimeBetweenAndIsDeletedFalse(
        //     pid, startUtc.plusMinutes(1), endUtc
        // );
        // for (VTECapriniScore vteScore : vteScores) {
        //     if (vteScore.getScoreTime() == null || vteScore.getTotalScore() == null) continue;
        //     LocalDateTime scoreTime = vteScore.getScoreTime();
        //     Map<String, String> scMap = scoreMap.computeIfAbsent(
        //         scoreTime, k -> new HashMap<>()
        //     );
        //     scMap.put(PS_VTE_CAPRINI, vteScore.getTotalScore().toString());
        // }

        // 填充PatientData
        for (Map.Entry<LocalDateTime, Map<String, String>> entry : scoreMap.entrySet()) {
            LocalDateTime effectiveTime = entry.getKey();
            Map<String, String> scMap = entry.getValue();
            if (scMap == null || scMap.isEmpty()) continue;
            PatientData patientData = patientDataMap.computeIfAbsent(
                effectiveTime, k -> new PatientData(effectiveTime)
            );
            patientData.nursingScores = scMap;
        }
    }

    private void getBgaData(
        Ah2PdfContext ctx, Long pid, LocalDateTime startUtc, LocalDateTime endUtc,
        /* OUT */ Map<LocalDateTime, PatientData> patientDataMap
    ) {
        BgaReader.Report report = bgaReader.readReportInclusive(
            pid, startUtc.plusMinutes(1), endUtc);
        for (Ah2BgaRow row : Ah2BgaRow.select(report, ctx, Ah2BgaRow.ANHUI)) {
            patientDataMap.computeIfAbsent(row.time(), PatientData::new).bgaCells = row.cells();
        }
    }

    private record TubeDependencies(TubeStatusListPB names, LocalDateTime nextUtc) {}

    private TubeDependencies getTubeData(
        Long pid, LocalDateTime startUtc, LocalDateTime endUtc, LocalDateTime cutOffUtc,
        /* OUT */ Map<LocalDateTime, PatientData> patientDataMap
    ) {
        // 本次查询已覆盖整段正文，顺便取出尚不可见的最早时刻供下次打印时检查。
        LocalDateTime next = null;
        for (PatientTubeRecord rec : ptrRepo.findByPidAndIsDeleted(pid, false)) {
            LocalDateTime insertedAt = rec.getInsertedAt();
            String tubeName = rec.getTubeName();
            if (insertedAt == null || insertedAt.isBefore(startUtc)
                || !insertedAt.isBefore(endUtc) || StrUtils.isBlank(tubeName)) continue;
            if (insertedAt.isAfter(cutOffUtc)) {
                if (next == null || insertedAt.isBefore(next)) next = insertedAt;
                continue;
            }

            PatientData patientData = patientDataMap.computeIfAbsent(
                insertedAt, k -> new PatientData(insertedAt)
            );
            patientData.tubeDataMap.computeIfAbsent(tubeName, k -> new HashMap<>());
        }

        // 用本次排版查询实际读到的名称，防止并发改名后把新名称写入旧排版的缓存。
        Map<Integer, String> names = new TreeMap<>();
        List<PatientTubeStatusBrief> briefs =
            ptsrRepo.findPatientTubeStatusBrief(pid, startUtc, endUtc);
        for (PatientTubeStatusBrief brief : briefs) {
            LocalDateTime recordedAt = brief.getRecordedAt();
            String tubeName = brief.getTubeName();
            String statusName = brief.getStatusName();
            String statusValue = brief.getValue();
            if (recordedAt == null || StrUtils.isBlank(tubeName)
                || StrUtils.isBlank(statusValue)) continue;
            if (recordedAt.isAfter(cutOffUtc)) {
                if (next == null || recordedAt.isBefore(next)) next = recordedAt;
                continue;
            }
            names.put(brief.getStatusId(), statusName);
            if (StrUtils.isBlank(statusName)) continue;

            PatientData patientData = patientDataMap.computeIfAbsent(
                recordedAt, k -> new PatientData(recordedAt)
            );
            patientData.tubeDataMap.computeIfAbsent(tubeName, k -> new HashMap<>())
                .put(statusName, statusValue);
        }
        TubeStatusListPB.Builder result = TubeStatusListPB.newBuilder();
        names.forEach((id, name) -> result.addStatusBuilder().setId(id).setName(name));
        return new TubeDependencies(result.build(), next);
    }

    private Ah2PageData convertToAh2PageData(
        Ah2PdfContext ctx, Map<LocalDateTime, PatientData> patientDataMap, LocalDateTime nowUtc
    ) {
        // 提取汇总单元格尺寸信息
        float summaryWidth = ctx.tblCommon.getWidth();
        ParamColMetaPB dtMeta = ctx.colMetaMap.get(AH2P_MMDD);
        if (dtMeta != null) summaryWidth -= dtMeta.getWidth();
        ParamColMetaPB timeMeta = ctx.colMetaMap.get(AH2P_HHMM);
        if (timeMeta != null) summaryWidth -= timeMeta.getWidth();
        ParamColMetaPB signatureMeta = ctx.colMetaMap.get(AH2P_SIGNATURE);
        if (signatureMeta != null) summaryWidth -= signatureMeta.getWidth();

        // 转化成 Ah2PageData
        List<Ah2PageData.RowBlock> rowBlocks = new ArrayList<>();
        for (Map.Entry<LocalDateTime, PatientData> entry : patientDataMap.entrySet()) {
            LocalDateTime timestamp = entry.getKey();
            PatientData patientData = entry.getValue();

            // 汇总行
            if (patientData.summary != null && !patientData.summary.isEmpty() && !timestamp.isAfter(nowUtc)) {
                Ah2PageData.RowBlock rowBlock = createSummaryRowBlock(ctx, timestamp, patientData, summaryWidth);
                rowBlocks.add(rowBlock);
            }

            // 普通行
            Ah2PageData.RowBlock rowBlock = createRowBlock(ctx, timestamp, patientData);
            if (rowBlock != null) rowBlocks.add(rowBlock);
        }
        rowBlocks.sort((rb1, rb2) -> {
            // 先按照timestamp排序（null排在末尾）
            int timestampComparison = Comparator.<LocalDateTime>nullsLast(Comparator.naturalOrder())
                .compare(rb1.timestamp, rb2.timestamp);
            if (timestampComparison != 0) return timestampComparison;
            // 再按照isSummaryRow排序，false在前，true在后
            return Boolean.compare(rb1.isSummaryRow, rb2.isSummaryRow);
        });
        Ah2PageData ah2PageData = new Ah2PageData();
        ah2PageData.rowBlocks = rowBlocks;
        return ah2PageData;
    }

    private Ah2PageData.RowBlock createSummaryRowBlock(
        Ah2PdfContext ctx, LocalDateTime timestamp, PatientData patientData, float summaryWidth
    ) {
        Ah2PageData.RowBlock rowBlock = new Ah2PageData.RowBlock();
        rowBlock.timestamp = timestamp;
        rowBlock.isSummaryRow = true;
        StringBuilder sb = new StringBuilder();
        sb.append(patientData.summaryTitle).append(": ");
        for (BalanceGroupSummaryPB bgs : patientData.summary) {
            sb.append(bgs.getDeptMonitoringGroupName()).append(" ");
            sb.append(bgs.getSumStr()).append("ml");

            List<String> paramSummaries = new ArrayList<>();
            for (BalanceParamRecordPB bpr : bgs.getParamRecordList()) {
                paramSummaries.add(bpr.getParamName() + ": " + bpr.getSumStr() + "ml");
            }
            if (!paramSummaries.isEmpty()) {
                sb.append(" (").append(String.join("; ", paramSummaries)).append(")");
            }

            sb.append("; ");
        }
        rowBlock.summary = new ArrayList<>();
        try {
            rowBlock.summary = JfkPdfUtils.getWrappedLines(
                ctx.font, ctx.tblTxtStyle.getFontSize(), summaryWidth,
                ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(sb.toString()))
            );
        } catch (Exception e) {
            log.error("Error wrapping text for summary: {}", e.getMessage());
        }

        // 汇总行的当班护士签名（仅最后一行放签名id）
        String nurseAccountIdStr = null;
        for (Pair<Pair<LocalDateTime/*start*/, LocalDateTime/*end*/>, Long/*accountId*/> shift :
            ctx.shiftNurses
        ) {
            LocalDateTime start = shift.getFirst().getFirst();
            LocalDateTime end = shift.getFirst().getSecond();
            Long accountId = shift.getSecond();
            if (timestamp.isAfter(start) && !timestamp.isAfter(end)) {  // summary的签名，算尾不算头
                nurseAccountIdStr = accountId == null ? null : accountId.toString();
                break;
            }
        }
        ArrayList<String> nurseLines = new ArrayList<>();
        for (int i = 0; i < rowBlock.summary.size(); ++i) {
            nurseLines.add("");
        }
        if (!StrUtils.isBlank(nurseAccountIdStr) && !nurseLines.isEmpty()) {
            nurseLines.set(nurseLines.size() - 1, nurseAccountIdStr);
        }
        rowBlock.wrappedLinesByParam.put(AH2P_SIGNATURE, nurseLines);
        return rowBlock;
    }

    private Ah2PageData.RowBlock createRowBlock(
        Ah2PdfContext ctx, LocalDateTime timestamp, PatientData patientData
    ) {
        Map<String, ValueMetaPB> paramMap = ctx.mpVmMap;
        Ah2PageData.RowBlock rowBlock = new Ah2PageData.RowBlock();
        rowBlock.timestamp = timestamp;
        int paramCountCnt = 0;
        // AH2P_CONSCIOUSNESS / MP_CONSCIOUSNESS
        String consciousnessStr = genConsciousnessStr(patientData.mpKvMap);
        if (!StrUtils.isBlank(consciousnessStr)) {
            rowBlock.wrappedLinesByParam.put(AH2P_CONSCIOUSNESS, new ArrayList<>(List.of(consciousnessStr)));
            paramCountCnt++;
        }
        paramCountCnt += setMonitoringItem(MP_LEFT_PUPIL_SIZE, AH2P_LEFT_PUPIL_SIZE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_RIGHT_PUPIL_SIZE, AH2P_RIGHT_PUPIL_SIZE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_LEFT_PUPIL_REFLEX, AH2P_LEFT_PUPIL_REFLEX,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_RIGHT_PUPIL_REFLEX, AH2P_RIGHT_PUPIL_REFLEX,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_TEMPERATURE, AH2P_TEMPERATURE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_SKIN_TEMPERATURE, AH2P_SKIN_TEMPERATURE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_HEART_RATE, AH2P_HEART_RATE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_HEART_RHYTHM, AH2P_HEART_RHYTHM,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_RESPIRATORY_RATE, AH2P_RESPIRATORY_RATE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setBloodPressure(
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_SPO2, AH2P_SPO2,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_CVP, AH2P_CVP,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_ICP, AH2P_ICP,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_BLOOD_GLUCOSE, AH2P_BLOOD_GLUCOSE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_HOURLY_INTAKE, AH2P_HOURLY_INTAKE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_ACCU_INTAKE, AH2P_TOTAL_INTAKE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_ACCU_OUTPUT, AH2P_ACCUMULATED_OUTPUT,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_URINE_OUTPUT, AH2P_URINE_OUTPUT,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_ACCU_URINE_OUTPUT, AH2P_ACCUMULATED_URINE_OUTPUT,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMedExeItems(ctx, patientData, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_GASTRIC_FLUID_VOLUME, AH2P_GASTRIC_FLUID_VOLUME,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_STOOL_VOLUME, AH2P_STOOL_VOLUME,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_CRRT_UF, AH2P_CRRT_UF,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        // AH2P_OTHER_OUTPUT_NAME & AH2P_OTHER_OUTPUT_VOLUME & AH2P_DRAINAGE_FLUID_COLOR
        paramCountCnt += setDrainageTubeItems(
            ctx, patientData.drainageTubeMap, rowBlock.wrappedLinesByParam);
        // AH2P_NURSING_RECORD
        paramCountCnt += setNursingRecords(
            ctx, patientData.nursingRecords, rowBlock.wrappedLinesByParam);
        // AH2P_SIGNATURE
        setNursingSignature(ctx, patientData, rowBlock.wrappedLinesByParam);
        paramCountCnt += setNursingScore(PS_BRADEN, AH2P_BRADEN,
            ctx, patientData.nursingScores, rowBlock.wrappedLinesByParam);
        paramCountCnt += setNursingScore(PS_MORSE, AH2P_MORSE,
            ctx, patientData.nursingScores, rowBlock.wrappedLinesByParam);
        paramCountCnt += setNursingScore(PS_AODLS, AH2P_AODLS,
            ctx, patientData.nursingScores, rowBlock.wrappedLinesByParam);
        paramCountCnt += setNursingScore(PS_VTE_CAPRINI, AH2P_VTE_CAPRINI,
            ctx, patientData.nursingScores, rowBlock.wrappedLinesByParam);
        paramCountCnt += setNursingScore(PS_CATHETER_SLIPPAGE, AH2P_CATHETER_SLIPPAGE,
            ctx, patientData.nursingScores, rowBlock.wrappedLinesByParam);
        paramCountCnt += setNursingScore(PS_RASS, AH2P_RASS,
            ctx, patientData.nursingScores, rowBlock.wrappedLinesByParam);
        paramCountCnt += setNursingScore(PS_FRS_V2, AH2P_CPOT_NRS,
            ctx, patientData.nursingScores, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_OXYGEN_DELIVERY_METHOD, AH2P_OXYGEN_DELIVERY_METHOD,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_RESPIRATORY_TUBE_DEPTH, AH2P_RESPIRATORY_TUBE_DEPTH,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);

        // 氧浓度 / 氧流量
        paramCountCnt += setOxygenConcentrationFlow(
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);

        paramCountCnt += setMonitoringItem(MP_VENT_CUFF_PRESSURE, AH2P_VENT_CUFF_PRESSURE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_RESPIRATORY_MODE, AH2P_RESPIRATORY_MODE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_RESPIRATORY_RATE_VENT, AH2P_RESPIRATORY_RATE_VENT,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_SET_TIDAL_VOLUME, AH2P_SET_TIDAL_VOLUME,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_FIO2, AH2P_FIO2,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_PS, AH2P_PS,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_PEEP, AH2P_PEEP,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_LEFT_BREATH_SOUNDS, AH2P_LEFT_BREATH_SOUNDS,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_RIGHT_BREATH_SOUNDS, AH2P_RIGHT_BREATH_SOUNDS,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_AIRWAY_HUMIDIFICATION, AH2P_AIRWAY_HUMIDIFICATION,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_ATOMIZATION, AH2P_ATOMIZATION,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_SPUTUM_AMOUNT, AH2P_SPUTUM_AMOUNT,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_SPUTUM_COLOR, AH2P_SPUTUM_COLOR,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_SUCTION_COUNT, AH2P_SUCTION_COUNT,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_BED_BATHING, AH2P_BED_BATHING,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_PERINEAL_CARE, AH2P_PERINEAL_CARE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_ORAL_CARE, AH2P_ORAL_CARE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_TRACHEOSTOMY_CARE, AH2P_TRACHEOSTOMY_CARE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_SKIN_CARE, AH2P_SKIN_CARE,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_WASH_HAIR, AH2P_WASH_HAIR,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_PULMONARY_PHYSIOTHERAPY, AH2P_PULMONARY_PHYSIOTHERAPY,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_LIMB_PNEUMATIC_THERAPY, AH2P_LIMB_PNEUMATIC_THERAPY,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_RESTRAINT, AH2P_RESTRAINT,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setMonitoringItem(MP_BODY_POSITION, AH2P_BODY_POSITION,
            ctx, paramMap, patientData.mpKvMap, rowBlock.wrappedLinesByParam);
        paramCountCnt += setBgaItems(ctx, patientData.bgaCells, rowBlock.wrappedLinesByParam);
        paramCountCnt += setTubeData(
            ctx, patientData.tubeDataMap, rowBlock.wrappedLinesByParam);

        ensureSignatureForRowBlock(ctx, rowBlock);

        if (paramCountCnt == 0) {
            return null;  // 空行不返回
        }
        return rowBlock;
    }

    private String genConsciousnessStr(
        Map<String, GenericValuePB> mpKvMap
    ) {
        GenericValuePB gvPb = mpKvMap.get(MP_CONSCIOUSNESS);
        if (gvPb == null) return null;
        String strVal = gvPb.getStrVal();
        if (strVal.equals("清醒")) return "1";
        if (strVal.equals("嗜睡")) return "2";
        if (strVal.equals("意识模糊")) return "3";
        if (strVal.equals("昏睡")) return "4";
        if (strVal.equals("浅昏迷")) return "5";
        if (strVal.equals("中度昏迷")) return "6";
        if (strVal.equals("深昏迷")) return "7";
        if (strVal.equals("药物镇静")) return "8";
        if (strVal.equals("植物状态")) return "9";
        if (strVal.equals("全麻未醒")) return "10";
        return null;
    }

    private float getBodyTextWidth(Ah2PdfContext ctx, float colWidth) {
        if (ctx == null || ctx.tblTxtStyle == null) return colWidth;
        float padding = Math.max(0f, ctx.tblTxtStyle.getPadding());
        return (padding > 0f && colWidth > 2f * padding) ? (colWidth - 2f * padding) : colWidth;
    }

    private int setMonitoringItem(
        String mpCode, String ah2pCode,
        Ah2PdfContext ctx,
        Map<String, ValueMetaPB> paramMap,
        Map<String, GenericValuePB> mpKvMap,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        if (StrUtils.isBlank(mpCode) || StrUtils.isBlank(ah2pCode) || ctx == null ||
            ctx.colMetaMap == null || paramMap == null || mpKvMap == null || wrappedLinesByParam == null
        ) {
            return 0;
        }
        ParamColMetaPB colMeta = ctx.colMetaMap.get(ah2pCode);
        ValueMetaPB valueMeta = null;
        if (mpCode.equals(MP_ACCU_INTAKE)) valueMeta = paramMap.get(MP_HOURLY_INTAKE);
        else if (mpCode.equals(MP_ACCU_OUTPUT)) valueMeta = paramMap.get(MP_HOURLY_OUTPUT);
        else if (mpCode.equals(MP_ACCU_URINE_OUTPUT)) valueMeta = paramMap.get(MP_URINE_OUTPUT);
        else valueMeta = paramMap.get(mpCode);
        GenericValuePB gvPb = mpKvMap.get(mpCode);
        if (colMeta == null || valueMeta == null || gvPb == null) {
            return 0;
        }
        String strVal = ValueMetaUtils.extractAndFormatParamValue(gvPb, valueMeta);
        if (StrUtils.isBlank(strVal)) {
            return 0;
        }
        try {
            List<String> wrappedLines = JfkPdfUtils.getWrappedLines(
                ctx.font, ctx.tblTxtStyle.getFontSize(), getBodyTextWidth(ctx, colMeta.getWidth()),
                ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(strVal))
            );
            if (wrappedLines != null && !wrappedLines.isEmpty()) {
                wrappedLinesByParam.put(ah2pCode, wrappedLines);
                return 1;
            }
        } catch (Exception e) {
            log.error("Error wrapping text for param {}: {}", mpCode, e.getMessage());
        }
        return 0;
    }

    private int setBloodPressure(
        Ah2PdfContext ctx,
        Map<String, ValueMetaPB> paramMap,
        Map<String, GenericValuePB> mpKvMap,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        if (ctx == null || ctx.colMetaMap == null ||
            paramMap == null || mpKvMap == null || wrappedLinesByParam == null
        ) {
            return 0;
        }

        // 列参数
        String ah2pCode = AH2P_NIBP_IBP;
        ParamColMetaPB colMeta = ctx.colMetaMap.get(ah2pCode);
        if (colMeta == null) return 0;

        // 提取有创血压
        ValueMetaPB mpIBPSValueMeta = paramMap.get(MP_IBP_S);
        GenericValuePB mpIBPSGvPb = mpKvMap.get(MP_IBP_S);
        ValueMetaPB mpIBPDValueMeta = paramMap.get(MP_IBP_D);
        GenericValuePB mpIBPDGvPb = mpKvMap.get(MP_IBP_D);
        String bpsStrVal = (mpIBPSValueMeta == null || mpIBPSGvPb == null) ? "" :
            ValueMetaUtils.extractAndFormatParamValue(mpIBPSGvPb, mpIBPSValueMeta);
        String bpdStrVal = (mpIBPDValueMeta == null || mpIBPDGvPb == null) ? "" :
            ValueMetaUtils.extractAndFormatParamValue(mpIBPDGvPb, mpIBPDValueMeta);

        if (StrUtils.isBlank(bpsStrVal) && StrUtils.isBlank(bpdStrVal)) {
            // 提取无创血压
            ValueMetaPB mpNIBPSValueMeta = paramMap.get(MP_NIBP_S);
            GenericValuePB mpNIBPSGvPb = mpKvMap.get(MP_NIBP_S);
            ValueMetaPB mpNIBPDValueMeta = paramMap.get(MP_NIBP_D);
            GenericValuePB mpNIBPDGvPb = mpKvMap.get(MP_NIBP_D);
            bpsStrVal = (mpNIBPSValueMeta == null || mpNIBPSGvPb == null) ? "" :
                ValueMetaUtils.extractAndFormatParamValue(mpNIBPSGvPb, mpNIBPSValueMeta);
            bpdStrVal = (mpNIBPDValueMeta == null || mpNIBPDGvPb == null) ? "" :
                ValueMetaUtils.extractAndFormatParamValue(mpNIBPDGvPb, mpNIBPDValueMeta);
        }

        String strVal = (StrUtils.isBlank(bpsStrVal) && StrUtils.isBlank(bpdStrVal)) ? "" :
            bpsStrVal + "/" + bpdStrVal;
        try {
            List<String> wrappedLines = JfkPdfUtils.getWrappedLines(
                ctx.font, ctx.tblTxtStyle.getFontSize(), getBodyTextWidth(ctx, colMeta.getWidth()),
                ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(strVal))
            );
            if (wrappedLines != null && !wrappedLines.isEmpty()) {
                wrappedLinesByParam.put(ah2pCode, wrappedLines);
                return 1;
            }
        } catch (Exception e) {
            log.error("Error wrapping text for param {}: {}", ah2pCode, e.getMessage());
        }
        return 0;
    }

    private int setMedExeItems(Ah2PdfContext ctx, PatientData patientData,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        if (ctx == null || patientData == null ||
            ((patientData.medExeList == null || patientData.medExeList.isEmpty()) &&
             (patientData.dietExeList == null || patientData.dietExeList.isEmpty())
            ) ||
            wrappedLinesByParam == null
        ) {
            return 0;
        }

        // 提取元数据
        ParamColMetaPB medColMeta = ctx.colMetaMap.get(AH2P_MED_EXEC);
        ParamColMetaPB dietColMeta = ctx.colMetaMap.get(AH2P_NASOGASTRIC);
        if (medColMeta == null || dietColMeta == null) {
            log.error("Missing colMeta for med or diet.");
            return 0;
        }

        // 执行用药
        int doseDecimalPlaces = ctx.medOrderGroupSettings.getDoseDecimalPlaces();
        int affectedCount = 0;
        try {
            List<String> medDescLines = new ArrayList<>();
            List<String> medVolLines = new ArrayList<>();
            for (MedExeRecordSummaryPB exeSum : patientData.medExeList) {
                // '%s(%s %s ml)' % (医嘱名称, 用药方式, 速度药速)
                String descStr = exeSum.getDosageGroupDisplayName() + "(" +
                    exeSum.getAdminName() + exeSum.getRateStr() + ")";
                List<String> wrappedLines = JfkPdfUtils.getWrappedLines(
                    ctx.font, ctx.tblTxtStyle.getFontSize(), getBodyTextWidth(ctx, medColMeta.getWidth()),
                    ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(descStr))
                );
                if (wrappedLines == null || wrappedLines.isEmpty()) continue;
                String medVolStr = StrUtils.formatDoubleOmittingIntegerFraction(
                    exeSum.getIntakeMl(), doseDecimalPlaces);
                medVolLines.add(medVolStr);
                for (int i = 1; i < wrappedLines.size(); i++) {
                    medVolLines.add("");  // 用药量列空行补齐
                }
                medDescLines.addAll(wrappedLines);
            }

            if (!medDescLines.isEmpty() && !medVolLines.isEmpty() &&
                medDescLines.size() == medVolLines.size()
            ) {
                wrappedLinesByParam.put(AH2P_MED_EXEC, medDescLines);
                wrappedLinesByParam.put(AH2P_MEDICATION_ML, medVolLines);
                affectedCount++;
            }
        } catch (Exception e) {
            log.error("Error wrapping text for param {}: {}", AH2P_MED_EXEC, e.getMessage());
        }

        // 饮食/鼻饲
        try {
            List<String> dietDescLines = new ArrayList<>();
            List<String> dietVolLines = new ArrayList<>();
            for (MedExeRecordSummaryPB exeSum : patientData.dietExeList) {
                String descStr = exeSum.getDosageGroupDisplayName();
                List<String> wrappedLines = JfkPdfUtils.getWrappedLines(
                    ctx.font, ctx.tblTxtStyle.getFontSize(), getBodyTextWidth(ctx, dietColMeta.getWidth()),
                    ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(descStr))
                );
                if (wrappedLines == null || wrappedLines.isEmpty()) continue;
                dietVolLines.add(StrUtils.formatDoubleOmittingIntegerFraction(
                    exeSum.getIntakeMl(), doseDecimalPlaces));
                for (int i = 1; i < wrappedLines.size(); i++) {
                    dietVolLines.add("");  // 用药量列空行补齐
                }
                dietDescLines.addAll(wrappedLines);
            }
            if (!dietDescLines.isEmpty() && !dietVolLines.isEmpty() &&
                dietDescLines.size() == dietVolLines.size()
            ) {
                wrappedLinesByParam.put(AH2P_NASOGASTRIC, dietDescLines);
                wrappedLinesByParam.put(AH2P_NASOGASTRIC_ML, dietVolLines);
                affectedCount++;
            }
        } catch (Exception e) {
            log.error("Error wrapping text for param {}: {}", AH2P_MED_EXEC, e.getMessage());
        }

        return affectedCount;
    }

    private int setDrainageTubeItems(
        Ah2PdfContext ctx,
        Map<String, DrainageTubeData> drainageTubeMap,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        if (ctx == null || drainageTubeMap == null || drainageTubeMap.isEmpty() ||
            wrappedLinesByParam == null
        ) {
            return 0;
        }

        // 提取元数据
        ParamColMetaPB nameColMeta = ctx.colMetaMap.get(AH2P_OTHER_OUTPUT_NAME);
        ParamColMetaPB volColMeta = ctx.colMetaMap.get(AH2P_OTHER_OUTPUT_VOLUME);
        ParamColMetaPB colorColMeta = ctx.colMetaMap.get(AH2P_DRAINAGE_FLUID_COLOR);
        if (nameColMeta == null || volColMeta == null || colorColMeta == null) {
            log.error("Missing colMeta for drainage tube.");
            return 0;
        }
        List<DrainageTubeData> tubeDataList = new ArrayList<>(drainageTubeMap.values());
        tubeDataList.sort(Comparator.comparing(t -> t.code));

        // 分行
        int affectedCount = 0;
        try {
            List<String> tubeNameLines = new ArrayList<>();
            List<String> tubeVolumeLines = new ArrayList<>();
            List<String> tubeColorLines = new ArrayList<>();
            for (DrainageTubeData tubeData : tubeDataList) {
                String tubeName = tubeData.tubeName;
                if (StrUtils.isBlank(tubeName)) continue;
                List<String> wrappedLines = JfkPdfUtils.getWrappedLines(
                    ctx.font, ctx.tblTxtStyle.getFontSize(), getBodyTextWidth(ctx, nameColMeta.getWidth()),
                    ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(tubeName))
                );
                List<String> wrappedVolLines = new ArrayList<>();
                if (!StrUtils.isBlank(tubeData.volume)) wrappedVolLines.add(tubeData.volume);
                for (int i = wrappedVolLines.size(); i < wrappedLines.size(); i++) {
                    wrappedVolLines.add("");  // 体积列空行补齐
                }
                List<String> wrappedColorLines = new ArrayList<>();
                if (!StrUtils.isBlank(tubeData.color)) wrappedColorLines.add(tubeData.color);
                for (int i = wrappedColorLines.size(); i < wrappedLines.size(); i++) {
                    wrappedColorLines.add("");  // 颜色列空行补齐
                }
                tubeNameLines.addAll(wrappedLines);
                tubeVolumeLines.addAll(wrappedVolLines);
                tubeColorLines.addAll(wrappedColorLines);
            }
            if (!tubeNameLines.isEmpty() && !tubeVolumeLines.isEmpty() && !tubeColorLines.isEmpty() &&
                tubeNameLines.size() == tubeVolumeLines.size() &&
                tubeNameLines.size() == tubeColorLines.size()
            ) {
                wrappedLinesByParam.put(AH2P_OTHER_OUTPUT_NAME, tubeNameLines);
                wrappedLinesByParam.put(AH2P_OTHER_OUTPUT_VOLUME, tubeVolumeLines);
                wrappedLinesByParam.put(AH2P_DRAINAGE_FLUID_COLOR, tubeColorLines);
                affectedCount++;
            }
        } catch (Exception e) {
            log.error("Error wrapping text for param {}: {}", AH2P_MED_EXEC, e.getMessage());
            return 0;
        }
        return affectedCount;
    }

    private int setNursingRecords(
        Ah2PdfContext ctx,
        List<Pair<String/*content*/, Long/*nurseAccountId*/>> nursingRecords,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        if (ctx == null || nursingRecords == null || nursingRecords.isEmpty() ||
            wrappedLinesByParam == null
        ) {
            return 0;
        }

        // 提取元数据
        ParamColMetaPB colMeta = ctx.colMetaMap.get(AH2P_NURSING_RECORD);
        if (colMeta == null) {
            log.error("Missing colMeta for nursing record.");
            return 0;
        }

        // 分行
        int affectedCount = 0;
        try {
            List<String> recordLines = new ArrayList<>();
            List<String> signatureLines = new ArrayList<>();
            for (Pair<String, Long> record : nursingRecords) {
                String content = record.getFirst();
                Long nurseAccountId = record.getSecond();
                if (StrUtils.isBlank(content)) continue;
                List<String> wrappedLines = JfkPdfUtils.getWrappedLines(
                    ctx.font, ctx.tblTxtStyle.getFontSize(), getBodyTextWidth(ctx, colMeta.getWidth()),
                    ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(content))
                );
                if (wrappedLines == null || wrappedLines.isEmpty()) continue;
                recordLines.addAll(wrappedLines);
                List<String> wrappedNurseLines = new ArrayList<>();
                for (int i = 1; i < wrappedLines.size(); i++) {
                    wrappedNurseLines.add("");  // 签名列空行补齐
                }
                wrappedNurseLines.add(nurseAccountId == null ? "" : nurseAccountId.toString());
                signatureLines.addAll(wrappedNurseLines);
            }
            if (!recordLines.isEmpty() && !signatureLines.isEmpty() &&
                recordLines.size() == signatureLines.size()
            ) {
                wrappedLinesByParam.put(AH2P_NURSING_RECORD, recordLines);
                wrappedLinesByParam.put(AH2P_SIGNATURE, signatureLines);
                affectedCount++;
            }
        } catch (Exception e) {
            log.error("Error wrapping text for param {}: {}", AH2P_NURSING_RECORD, e.getMessage());
            return 0;
        }
        return affectedCount;
    }

    private void setNursingSignature(
        Ah2PdfContext ctx,
        PatientData patientData,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        if (ctx == null || patientData == null ||
            (patientData.nursingRecords != null && !patientData.nursingRecords.isEmpty()) ||
            wrappedLinesByParam == null
        ) {
            return;
        }

        // 非整点&整点时间，都需要签名
        LocalDateTime ts = patientData.effectiveTime;
        if (ts == null) return;

        // 获取当班护士
        String nurseIdStr = getShiftNurseIdStr(ctx, ts);
        if (StrUtils.isBlank(nurseIdStr)) return;
        wrappedLinesByParam.put(AH2P_SIGNATURE, new ArrayList<>(List.of(nurseIdStr)));

        return;
    }

    private void ensureSignatureForRowBlock(Ah2PdfContext ctx, Ah2PageData.RowBlock rowBlock) {
        if (ctx == null || rowBlock == null || rowBlock.isSummaryRow) return;
        if (rowBlock.wrappedLinesByParam == null || rowBlock.wrappedLinesByParam.isEmpty()) return;
        List<String> sigLines = rowBlock.wrappedLinesByParam.get(AH2P_SIGNATURE);
        boolean hasSignature = sigLines != null && sigLines.stream().anyMatch(line -> !StrUtils.isBlank(line));
        if (hasSignature) return;

        String nurseIdStr = getShiftNurseIdStr(ctx, rowBlock.timestamp);
        if (StrUtils.isBlank(nurseIdStr)) return;

        int maxLines = 0;
        for (List<String> lines : rowBlock.wrappedLinesByParam.values()) {
            if (lines != null) maxLines = Math.max(maxLines, lines.size());
        }
        if (maxLines <= 0) return;

        List<String> newSigLines = new ArrayList<>();
        for (int i = 0; i < maxLines - 1; i++) newSigLines.add("");
        newSigLines.add(nurseIdStr);
        rowBlock.wrappedLinesByParam.put(AH2P_SIGNATURE, newSigLines);
    }

    private String getShiftNurseIdStr(Ah2PdfContext ctx, LocalDateTime ts) {
        if (ctx == null || ctx.shiftNurses == null || ts == null) return null;
        for (Pair<Pair<LocalDateTime/*start*/, LocalDateTime/*end*/>, Long/*accountId*/> shift : ctx.shiftNurses) {
            LocalDateTime start = shift.getFirst().getFirst();
            LocalDateTime end = shift.getFirst().getSecond();
            Long accountId = shift.getSecond();
            if (start == null || end == null) continue;
            if (!ts.isBefore(start) && ts.isBefore(end)) {
                return accountId == null ? null : accountId.toString();
            }
        }
        return null;
    }

    private int setOxygenConcentrationFlow(
        Ah2PdfContext ctx,
        Map<String, ValueMetaPB> paramMap,
        Map<String, GenericValuePB> mpKvMap,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        String ah2pCode = AH2P_OXYGEN_CONCENTRATION_FLOW;
        ParamColMetaPB colMeta = ctx.colMetaMap.get(ah2pCode);
        if (colMeta == null) return 0;


        // 氧浓度
        ValueMetaPB ocValueMeta = paramMap.get(MP_VENT_OXYGEN_CONCENTRATION);
        GenericValuePB ocGvPb = mpKvMap.get(MP_VENT_OXYGEN_CONCENTRATION);
        String ocStrVal = ValueMetaUtils.extractAndFormatParamValue(ocGvPb, ocValueMeta);

        // 氧流量
        ValueMetaPB ofValueMeta = paramMap.get(MP_VENT_OXYGEN_FLOW_RATE);
        GenericValuePB ofGvPb = mpKvMap.get(MP_VENT_OXYGEN_FLOW_RATE);
        String ofStrVal = ValueMetaUtils.extractAndFormatParamValue(ofGvPb, ofValueMeta);

        String strVal = StrUtils.isBlank(ocStrVal) ?
            (StrUtils.isBlank(ofStrVal) ? "" : ofStrVal) :
            (StrUtils.isBlank(ofStrVal) ? ocStrVal : ocStrVal + "/" + ofStrVal);
        if (StrUtils.isBlank(strVal)) return 0;

        try {
            List<String> wrappedLines = JfkPdfUtils.getWrappedLines(
                ctx.font, ctx.tblTxtStyle.getFontSize(), getBodyTextWidth(ctx, colMeta.getWidth()),
                ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(strVal))
            );
            if (wrappedLines != null && !wrappedLines.isEmpty()) {
                wrappedLinesByParam.put(ah2pCode, wrappedLines);
                return 1;
            }
        } catch (Exception e) {
            log.error("Error wrapping text for param {}: {}", ah2pCode, e.getMessage());
        }
        return 0;
    }

    private int setNursingScore(
        String mpCode, String ah2pCode,
        Ah2PdfContext ctx,
        Map<String/*scoreGroupCode*/, String/*scoreStr*/> nursingScores,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        String scoreStr = nursingScores.get(mpCode);
        if (StrUtils.isBlank(scoreStr)) return 0;
        wrappedLinesByParam.put(ah2pCode, new ArrayList<>(List.of(scoreStr)));
        return 1;
    }

    private int setBgaItems(
        Ah2PdfContext ctx, Map<String, String> cells,
        /* OUT */ Map<String, List<String>> wrappedLinesByParam
    ) {
        int count = 0;
        for (Map.Entry<String, String> cell : cells.entrySet()) {
            String column = cell.getKey();
            float width = getBodyTextWidth(ctx, ctx.colMetaMap.get(column).getWidth());
            try {
                List<String> lines = JfkPdfUtils.getWrappedLines(
                    ctx.font, ctx.tblTxtStyle.getFontSize(), width,
                    ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(cell.getValue())));
                if (lines != null && !lines.isEmpty()) {
                    wrappedLinesByParam.put(column, lines);
                    count++;
                }
            } catch (Exception e) {
                log.error("血气护理单列 {} 换行失败", column, e);
            }
        }
        return count;
    }

    private int setTubeData(
        Ah2PdfContext ctx,
        Map<String, Map<String, String>> tubeDataMap,
        Map<String, List<String>> wrappedLinesByParam /*output param*/
    ) {
        if (tubeDataMap == null || tubeDataMap.isEmpty() || wrappedLinesByParam == null) {
            return 0;
        }

        ParamColMetaPB tubeNameColMeta = ctx.colMetaMap.get(AH2P_TUBE_NAME);
        ParamColMetaPB tubeDepthColMeta = ctx.colMetaMap.get(AH2P_TUBE_DEPTH);
        ParamColMetaPB dressingChangeColMeta = ctx.colMetaMap.get(AH2P_TUBE_DRESSING_CHANGE);
        ParamColMetaPB normalColMeta = ctx.colMetaMap.get(AH2P_TUBE_NORMAL);
        ParamColMetaPB abnormalColMeta = ctx.colMetaMap.get(AH2P_TUBE_ABNORMAL);
        if (tubeNameColMeta == null || tubeDepthColMeta == null || dressingChangeColMeta == null ||
            normalColMeta == null || abnormalColMeta == null
        ) {
            return 0;
        }

        int affectedCount = 0;
        for (Map.Entry<String, Map<String, String>> entry : tubeDataMap.entrySet()) {
            String tubeName = entry.getKey();
            Map<String, String> statusMap = entry.getValue();

            // 管道名称
            try {
                List<String> wrappedLines = JfkPdfUtils.getWrappedLines(
                    ctx.font, ctx.tblTxtStyle.getFontSize(), getBodyTextWidth(ctx, tubeNameColMeta.getWidth()),
                    ctx.tblTxtStyle.getCharSpacing(), new ArrayList<>(List.of(tubeName))
                );
                if (wrappedLines != null && !wrappedLines.isEmpty()) {
                    wrappedLinesByParam.put(AH2P_TUBE_NAME, wrappedLines);
                    affectedCount += 1;
                } else continue;
            } catch (Exception e) {
                log.error("Error wrapping text for tube {}: {}", tubeName, e.getMessage());
                continue;
            }

            // 置管深度
            String tubeDepthValue = statusMap.get(TUBE_DEPTH_STATUS_NAME);
            if (!StrUtils.isBlank(tubeDepthValue)) {
                wrappedLinesByParam.put(AH2P_TUBE_DEPTH, new ArrayList<>(List.of(tubeDepthValue)));
            }

            // 置管状态
            String tubeStateValue = statusMap.get(TUBE_STATE_STATUS_NAME);
            if (!StrUtils.isBlank(tubeStateValue)) {
                Set<String> states = Arrays.stream(tubeStateValue.split(","))
                    .collect(Collectors.toSet());
                if (states.contains(TUBE_STATE_NORMAL)) {
                    wrappedLinesByParam.put(AH2P_TUBE_NORMAL, new ArrayList<>(List.of("√")));
                }
                if (states.contains(TUBE_STATE_ABNORMAL)) {
                    wrappedLinesByParam.put(AH2P_TUBE_ABNORMAL, new ArrayList<>(List.of("√")));
                }
                if (states.contains(TUBE_STATE_DRESSING_CHANGE)) {
                    wrappedLinesByParam.put(AH2P_TUBE_DRESSING_CHANGE, new ArrayList<>(List.of("√")));
                }
            }
        }
        return affectedCount;
    }

    private List<Ah2PageData> paginateData(
        List<Ah2PageData> dailyDataList, LocalDateTime dailyDataStartMidnightUtc,
        LocalDateTime admissionTimeUtc, int linesPerPage, int startPageNumber
    ) {
        if (dailyDataStartMidnightUtc == null || admissionTimeUtc == null
            || dailyDataList == null || dailyDataList.isEmpty() || linesPerPage <= 0) {
            return new ArrayList<>();
        }

        int normalizedStartPageNumber = Math.max(startPageNumber, 1);
        List<Ah2PageData> pageDataList = new ArrayList<>();
        Ah2PageData curPage = new Ah2PageData();
        curPage.pageNumber = normalizedStartPageNumber;
        curPage.pageStartTs = dailyDataStartMidnightUtc;
        int curPageLines = 0;
        LocalDateTime curPageDate = dailyDataStartMidnightUtc;

        // 相邻统计日切点重叠时，正文和汇总仍按时间顺序分页。
        List<Ah2PageData.RowBlock> orderedRows = dailyDataList.stream()
            .flatMap(day -> day.rowBlocks.stream())
            .sorted(Comparator.comparing(row -> row.timestamp,
                Comparator.nullsLast(Comparator.naturalOrder())))
            .toList();
        for (Ah2PageData.RowBlock rowBlock : orderedRows) {
            // 过滤 admissionTimeUtc 之前的数据，以及空行
            if (rowBlock.timestamp == null) {
                log.error("rowBlock.timestamp is null");
                continue;
            }
            if (rowBlock.timestamp != null && rowBlock.timestamp.isBefore(admissionTimeUtc)) {
                continue;
            }
            if (rowBlock.isSummaryRow &&
                (rowBlock.summary == null || rowBlock.summary.isEmpty())
            ) {
                continue;
            } else if (!rowBlock.isSummaryRow &&
                (rowBlock.wrappedLinesByParam == null || rowBlock.wrappedLinesByParam.isEmpty())
            ) {
                continue;
            }

            // 统计 RowBlock 行数
            int nLines = 0;
            List<String> summaryLines = rowBlock.summary;
            List<String> summarySignLines = rowBlock.wrappedLinesByParam == null ? null :
                rowBlock.wrappedLinesByParam.get(AH2P_SIGNATURE);
            List<Pair<String, List<String>>> paramLines = new ArrayList<>();
            if (rowBlock.isSummaryRow) {
                if (summaryLines == null) {
                    log.error("summaryLines is null");
                    continue;
                }
                nLines = rowBlock.summary.size();
            } else {
                for (Map.Entry<String, List<String>> entry :
                    rowBlock.wrappedLinesByParam.entrySet()) {
                    String paramCode = entry.getKey();
                    List<String> wrappedLines = entry.getValue();
                    if (paramCode == null || wrappedLines == null) continue;
                    paramLines.add(new Pair<>(paramCode, wrappedLines));
                    nLines = Math.max(nLines, wrappedLines.size());
                }
                if (nLines == 0) nLines = 1;
            }

            // 将 RowBlock 拆分成多页
            if (curPageDate == null || curPageDate.isBefore(rowBlock.timestamp)) {
                curPageDate = rowBlock.timestamp;
            }
            LocalDateTime ts = rowBlock.timestamp;
            boolean leadingDataBlock = true;
            while (nLines > 0) {
                int linesToAdd = Math.min(nLines, linesPerPage - curPageLines);

                // 在当前页中添加RowBlock片段
                Ah2PageData.RowBlock newRowBlock = new Ah2PageData.RowBlock();
                newRowBlock.timestamp = ts;
                newRowBlock.isSummaryRow = rowBlock.isSummaryRow;
                newRowBlock.startRow = curPageLines;
                newRowBlock.totalRows = linesToAdd;
                newRowBlock.leadingDataBlock = leadingDataBlock;
                if (rowBlock.isSummaryRow) {
                    newRowBlock.summary = new ArrayList<>(summaryLines.subList(
                        summaryLines.size() - nLines, // [fromIndex,
                        summaryLines.size() - nLines + linesToAdd  // toIndex)
                    ));
                    if (summarySignLines != null && !summarySignLines.isEmpty()) {
                        newRowBlock.wrappedLinesByParam.put(AH2P_SIGNATURE,
                            new ArrayList<>(summarySignLines.subList(
                                summarySignLines.size() - nLines, // [fromIndex,
                                summarySignLines.size() - nLines + linesToAdd  // toIndex)
                            ))
                        );
                    }
                } else {
                    Map<String, List<String>> newWrappedLinesByParam = new HashMap<>();
                    List<Pair<String, List<String>>> remainingParamLines = new ArrayList<>();
                    for (Pair<String, List<String>> paramLine : paramLines) {
                        String paramCode = paramLine.getFirst();
                        List<String> wrappedLines = paramLine.getSecond();

                        if (wrappedLines.size() <= linesToAdd) {
                            newWrappedLinesByParam.put(paramCode, new ArrayList<>(wrappedLines));
                        } else {
                            newWrappedLinesByParam.put(
                                paramCode,
                                new ArrayList<>(wrappedLines.subList(
                                    0/* [fromIndex, */, linesToAdd/* toIndex) */
                                ))
                            );
                            remainingParamLines.add(new Pair<>(
                                paramCode,
                                new ArrayList<>(wrappedLines.subList(
                                    linesToAdd/* [fromIndex, */, wrappedLines.size()/* toIndex) */
                                ))
                            ));
                        }
                    }
                    newRowBlock.wrappedLinesByParam = newWrappedLinesByParam;
                    paramLines = remainingParamLines;
                }
                curPage.rowBlocks.add(newRowBlock);

                // 如果当前页满了，开启新页
                curPageLines += linesToAdd;
                if (curPageLines >= linesPerPage) {
                    LocalDateTime curPageDateLocal =
                        TimeUtils.getLocalDateTimeFromUtc(curPageDate, ZONE_ID);
                    curPage.yearStr = curPageDateLocal == null
                        ? "" : String.valueOf(curPageDateLocal.getYear());
                    curPage.pageEndTs = curPageDate;
                    pageDataList.add(curPage);

                    // 开新的一页
                    curPage = new Ah2PageData();
                    curPage.pageNumber = normalizedStartPageNumber + pageDataList.size();
                    curPageLines = 0;
                    curPage.pageStartTs = curPageDate;
                }

                // 继续处理当前rowBlock
                nLines -= linesToAdd;
                leadingDataBlock = false;  // 只有第一个子页保留时间戳
            }
        }

        // 将剩余页放入
        if (curPage.rowBlocks != null && !curPage.rowBlocks.isEmpty()) {
            LocalDateTime curPageDateLocal =
                TimeUtils.getLocalDateTimeFromUtc(curPageDate, ZONE_ID);
            curPage.yearStr = curPageDateLocal == null
                ? "" : String.valueOf(curPageDateLocal.getYear());
            curPage.pageEndTs = curPageDate;
            pageDataList.add(curPage);
        }

        return pageDataList;
    }

    // 系统配置
    private final String ZONE_ID;
    private final List<String> statusCodeMsgs;
    private final SettingsStore settingsStore;
    private final ValueMetaPB DRAINAGE_TUBE_COLOR_META;
    private final Set<String> medExeAdminCodes;
    private final Set<String> dietAdminCodes;

    // 公共服务
    private final Ah2ReportDayPlanner reportDayPlanner;
    private final PatientReader patientReader;
    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientMonMetaService patientMonMetaService;
    private final BalanceStatsService balanceStatsService;
    private final BalanceRecordMapper balanceMapper;
    private final MedicationIntakeReportReader intakeReports;
    private final PatientDrainageReader patientDrainageReader;
    private final TubeTypeReader tubeTypes;
    private final Ah2NursingReportCacheService ah2ReportCacheService;
    private final LockExecutor lockExecutor;
    private final PatientMonitoringRecordRepository pmrRepo;
    private final NursingRecordRepository nrRepo;
    private final PatientShiftRecordRepository psrRepo;
    private final PatientScoreRepository psRepo;
    private final VTECapriniScoreRepository vteCapriniScoreRepo;
    private final BgaReader bgaReader;
    private final PatientNursingReportRepository pnrRepo;
    private final PatientTubeRecordRepository ptrRepo;
    private final PatientTubeStatusRecordRepository ptsrRepo;
    private final AccountRepository accountRepo;
    private final PatientSettingsRepository patientSettingsRepository;

    private Map<String, Long> accountIdToPk;

    // 病人报表数据处理状态
    private final long GENERATION_LOCK_STALE_MS;
    private static class PidInFlight {
        public PidInFlight() {
            startedAt = System.currentTimeMillis();
            lastProgressAt = null;
        }
        public final long startedAt;
        public LocalDateTime lastProgressAt;
    }
    private final ConcurrentHashMap<Long/*pid*/, PidInFlight> processingPids;

}
