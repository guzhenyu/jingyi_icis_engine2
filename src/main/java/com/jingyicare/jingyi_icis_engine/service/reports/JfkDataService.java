package com.jingyicare.jingyi_icis_engine.service.reports;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.CompactReportDay;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.JfkDataSourceHandler;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.JfkDataSourceSupport;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.JfkPatientInfo;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.JfkDataSourceSupport.PatientDayContext;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

@Service
@Slf4j
public class JfkDataService {
    public JfkDataService(
        @Autowired JfkDataSourceSupport support,
        @Autowired List<JfkDataSourceHandler> handlers,
        PlatformTransactionManager transactionManager,
        LockExecutor lockExecutor,
        NursingReportReader reportReader
    ) {
        this.support = support;
        this.reportReader = reportReader;
        this.batchTransaction = new TransactionTemplate(transactionManager);
        this.lockExecutor = lockExecutor;

        Map<String, JfkDataSourceHandler> nextHandlerMap = new LinkedHashMap<>();
        for (JfkDataSourceHandler handler : handlers) {
            JfkDataSourceHandler previous = nextHandlerMap.put(handler.getMetaId(), handler);
            if (previous != null) {
                throw new IllegalStateException(
                    "Duplicate JFK data source handler: " + handler.getMetaId()
                );
            }
        }
        this.handlerMap = Collections.unmodifiableMap(nextHandlerMap);
    }

    public Pair<ReturnCode, JfkDataSourcePB> getDataSource(JfkDataSourcePB input) {
        return getDataSource(input, false, null);
    }

    private Pair<ReturnCode, JfkDataSourcePB> getDataSource(
        JfkDataSourcePB input, boolean batchGroupLocksHeld, CompactReportDay day
    ) {
        JfkDataSourceHandler handler = handlerMap.get(input.getMetaId());
        if (handler == null) {
            log.error("Unsupported JFK data source metaId: {}", input.getMetaId());
            return new Pair<>(
                ReturnCodeUtils.getReturnCode(support.getStatusMsgList(), StatusCode.INTERNAL_EXCEPTION),
                null
            );
        }
        if (day != null && handler instanceof JfkDataSourceHandler.WithSnapshot reader) {
            return reader.handleWithSnapshot(input, day, batchGroupLocksHeld);
        }
        if (batchGroupLocksHeld
            && handler instanceof JfkDataSourceHandler.WithPatientMonitoringGroups layout) {
            return layout.handleWithPatientMonitoringGroupLock(input);
        }
        return handler.handle(input);
    }

    public <T> T getDataSources(
        List<JfkDataSourcePB> inputs, Function<DataSourcesResult, T> finish
    ) {
        return getDataSources(inputs, null, finish);
    }

    public <T> T getCompactDataSources(
        MonitoringReportRequest request, List<JfkDataSourcePB> inputs,
        Function<DataSourcesResult, T> finish
    ) {
        // 每份护理单只加载一次临床快照，后续数据源共享本次结果。
        for (JfkDataSourcePB input : inputs) {
            if (!(handlerMap.get(input.getMetaId()) instanceof JfkDataSourceHandler.WithSnapshot)) {
                continue;
            }
            long pid = request.getPid();
            Pair<ReturnCode, PatientDayContext> result = support.resolvePatientDayContext(
                pid, TimeUtils.toIso8601String(request.getQueryStartUtc(), "UTC"));
            if (result.getFirst().getCode() != StatusCode.OK_VALUE) {
                return finish.apply(new DataSourcesResult(
                    result.getFirst(), List.of(), input.getMetaId()));
            }
            PatientDayContext context = result.getSecond();
            String deptId = context.patient().getDeptId();
            CompactReportDay day;
            try {
                day = new CompactReportDay(pid, deptId, context.dayWindow(),
                    reportReader.readDay(pid, deptId, context.dayWindow()));
            } catch (RuntimeException e) {
                log.error("Failed to load nursing report snapshot, pid={}", pid, e);
                ReturnCode failure = ReturnCodeUtils.getReturnCode(
                    support.getStatusMsgList(), StatusCode.INTERNAL_EXCEPTION);
                return finish.apply(new DataSourcesResult(failure, List.of(), input.getMetaId()));
            }
            return getDataSources(inputs, day, finish);
        }
        return getDataSources(inputs, finish);
    }

    private <T> T getDataSources(
        List<JfkDataSourcePB> inputs, CompactReportDay day, Function<DataSourcesResult, T> finish
    ) {
        List<JfkDataSourcePB> outputs = new ArrayList<>();
        for (int index = 0; index < inputs.size(); index++) {
            JfkDataSourcePB input = inputs.get(index);
            JfkDataSourceHandler handler = handlerMap.get(input.getMetaId());
            // 同时支持独立写回和快照读取的数据源，打印时必须优先走快照路径。
            if (handler instanceof JfkDataSourceHandler.Transactional writer
                && !(day != null && handler instanceof JfkDataSourceHandler.WithSnapshot)) {
                // 先顺序处理只读的数据源，首个写入数据源只在轮到它时才准备。
                Supplier<Pair<ReturnCode, JfkDataSourcePB>> execute = writer.prepare(input);
                List<JfkDataSourcePB> remaining = inputs.subList(index + 1, inputs.size());
                List<String> groupKeys = monitoringGroupKeys(remaining);
                boolean batchGroupLocksHeld = !groupKeys.isEmpty();
                List<String> lockKeys = new ArrayList<>(groupKeys);
                lockKeys.addAll(writer.transactionLockKeys(input));
                for (JfkDataSourcePB next : remaining) {
                    if (handlerMap.get(next.getMetaId())
                        instanceof JfkDataSourceHandler.Transactional laterWriter) {
                        lockKeys.addAll(laterWriter.transactionLockKeys(next));
                    }
                }
                Supplier<T> runBatch = () -> {
                    DataSourcesResult failure = appendOutput(input, execute.get(), outputs);
                    if (failure != null) return finish.apply(failure);
                    for (JfkDataSourcePB next : remaining) {
                        // 只有轮到当前数据源才执行校验、读取或初始化分组。
                        failure = appendOutput(
                            next, getDataSource(next, batchGroupLocksHeld, day), outputs);
                        if (failure != null) return finish.apply(failure);
                    }
                    return finish.apply(success(outputs));
                };
                return lockKeys.isEmpty()
                    ? batchTransaction.execute(ignored -> runBatch.get())
                    : lockExecutor.execute(lockKeys, runBatch);
            }
            DataSourcesResult failure = appendOutput(
                input, getDataSource(input, false, day), outputs);
            if (failure != null) return finish.apply(failure);
        }
        return finish.apply(success(outputs));
    }

    private List<String> monitoringGroupKeys(List<JfkDataSourcePB> inputs) {
        List<String> keys = new ArrayList<>();
        for (JfkDataSourcePB input : inputs) {
            if (handlerMap.get(input.getMetaId())
                instanceof JfkDataSourceHandler.WithPatientMonitoringGroups layout) {
                Long pid = layout.monitoringGroupPatientId(input);
                if (pid != null && pid > 0) {
                    keys.add(LockKeys.patientMonitoringGroups(pid));
                }
            }
        }
        return keys;
    }

    private static DataSourcesResult appendOutput(
        JfkDataSourcePB input, Pair<ReturnCode, JfkDataSourcePB> result,
        /* OUT */ List<JfkDataSourcePB> outputs
    ) {
        if (result.getFirst().getCode() != StatusCode.OK_VALUE) {
            return new DataSourcesResult(result.getFirst(), List.of(), input.getMetaId());
        }
        if (result.getSecond() != null) outputs.add(result.getSecond());
        return null;
    }

    private DataSourcesResult success(List<JfkDataSourcePB> outputs) {
        return new DataSourcesResult(ReturnCodeUtils.getReturnCode(
            support.getStatusMsgList(), StatusCode.OK), List.copyOf(outputs), "");
    }

    public Pair<ReturnCode, JfkDataSourcePB> getPatientInfo(JfkDataSourcePB input) {
        return getDataSource(input);
    }

    public Pair<ReturnCode, JfkDataSourcePB> getWardReportSummary(JfkDataSourcePB input) {
        return getDataSource(input);
    }

    public Pair<ReturnCode, JfkDataSourcePB> getWardReportPatients(JfkDataSourcePB input) {
        return getDataSource(input);
    }

    public Pair<ReturnCode, JfkDataSourcePB> getRassDataSource(JfkDataSourcePB input) {
        return getDataSource(input);
    }

    public Pair<ReturnCode, JfkDataSourcePB> getCpotDataSource(JfkDataSourcePB input) {
        return getDataSource(input);
    }

    public Pair<ReturnCode, JfkDataSourcePB> getTestDataSource1(JfkDataSourcePB input) {
        return getDataSource(input);
    }

    public Pair<ReturnCode, JfkPatientInfo> getJfkPatientInfo(Long pid, LocalDateTime shiftTimeStart) {
        return support.getJfkPatientInfo(pid, shiftTimeStart);
    }

    public record DataSourcesResult(
        ReturnCode returnCode, List<JfkDataSourcePB> dataSources, String failedMetaId
    ) {}

    private final JfkDataSourceSupport support;
    private final TransactionTemplate batchTransaction;
    private final LockExecutor lockExecutor;
    private final NursingReportReader reportReader;
    private final Map<String, JfkDataSourceHandler> handlerMap;
}
