package com.jingyicare.jingyi_icis_engine.service.monitorings.meta;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.DeptMonitoringGroup;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.DeptMonitoringGroupParam;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.MonitoringParam;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringGroup;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringGroupParam;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringGroupsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SyncPatientMonitoringGroupsFromDeptReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdatePatientMonitoringGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceDisplayRangeResolver;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class PatientMonMetaService {
    public PatientMonMetaService(
        Config config,
        PatientMonMetaReader patientMonMetaReader,
        DeptMonMetaReader deptMonMetaReader,
        PatientReader patientReader,
        PatientMonitoringGroupRepository patientGroupRepository,
        PatientMonitoringGroupParamRepository patientGroupParamRepository,
        UserQuery userQuery,
        PatientDrainageReader patientDrainageReader,
        BalanceDisplayRangeResolver balanceDisplayRangeResolver,
        MonEnums monEnums,
        LockExecutor lockExecutor,
        @Value("${monitoring.enable_drainage:true}") boolean enableDrainage,
        @Value("${monitoring.enable_drainage_params:true}") boolean enableDrainageParams
    ) {
        this.patientMonMetaReader = patientMonMetaReader;
        this.deptMonMetaReader = deptMonMetaReader;
        this.patientReader = patientReader;
        this.patientGroupRepository = patientGroupRepository;
        this.patientGroupParamRepository = patientGroupParamRepository;
        this.userQuery = userQuery;
        this.patientDrainageReader = patientDrainageReader;
        this.balanceDisplayRangeResolver = balanceDisplayRangeResolver;
        this.monEnums = monEnums;
        this.lockExecutor = lockExecutor;
        this.statusCodeMsgList = config.getText().getStatusCodeMsgList();
        this.tubeParamList = config.getTube().getTubeSetting().getParamList();
        this.enableDrainage = enableDrainage;
        this.enableDrainageParams = enableDrainageParams;
    }

    public GetPatientMonitoringGroupsResp getPatientMonitoringGroupsForDisplay(String reqJson) {
        GetPatientMonitoringGroupsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(reqJson, GetPatientMonitoringGroupsReq.newBuilder());
        } catch (Exception e) {
            log.error("解析患者观察项分组查询请求失败", e);
            return GetPatientMonitoringGroupsResp.newBuilder().setRt(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.PARSE_JSON_FAILED)).build();
        }

        GetPatientMonitoringGroupsResp.Builder resp = GetPatientMonitoringGroupsResp.newBuilder();
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return resp.setRt(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND)).build();
        }

        long pid = req.getPid();
        String deptId = req.getDeptId();
        PatientRecord patient = patientReader.findById(pid).orElse(null);
        if (patient == null) {
            return resp.setRt(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.PATIENT_NOT_FOUND)).build();
        }
        if (!Objects.equals(patient.getDeptId(), deptId)) {
            return resp.setRt(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.PATIENT_DEPT_MISMATCH)).build();
        }

        int groupType = req.getGroupType();
        List<String> tubeParamCodes = List.of();
        if (enableDrainage && groupType == MonEnums.GROUP_TYPE_BALANCE) {
            LocalDateTime start = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
            LocalDateTime end = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
            Pair<LocalDateTime, LocalDateTime> range =
                balanceDisplayRangeResolver.resolve(deptId, start, end);
            tubeParamCodes = patientDrainageReader.listParamCodes(
                pid, range.getFirst(), range.getSecond());
        }
        return resp.setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .addAllMonitoringGroup(listPatientMonitoringGroups(
                pid, deptId, groupType, tubeParamCodes, account.autoAcctId()))
            .build();
    }

    public List<MonitoringGroupBetaPB> listPatientMonitoringGroups(
        Long pid, String deptId, int groupType, List<String> tubeParamCodes, String accountId
    ) {
        if (pid == null || pid <= 0) throw new IllegalArgumentException("pid must be positive");

        Map<String, MonitoringParam> paramsByCode =
            deptMonMetaReader.listEffectiveMonitoringParams(deptId);
        List<MonitoringGroupPB> groups = loadPatientGroups(
            pid, deptId, groupType, accountId, paramsByCode.keySet());
        return toMonitoringGroupBetaPBs(deptId, tubeParamCodes, paramsByCode, groups);
    }

    /** 护理单只读已有绑定，尚未配置的患者按科室默认分组展示，不初始化患者分组。 */
    public List<MonitoringGroupBetaPB> reportGroups(
        long pid, String deptId, int groupType, List<String> tubeCodes
    ) {
        Map<String, MonitoringParam> params =
            deptMonMetaReader.listEffectiveMonitoringParams(deptId);
        List<MonitoringGroupPB> groups = patientMonMetaReader.listGroups(
            pid, deptId, groupType, params::containsKey);
        return toMonitoringGroupBetaPBs(deptId, tubeCodes, params, groups);
    }

    // 患者分组可能需要初始化，必须在取得监护记录锁之前装配。
    public List<MonitoringGroupBetaPB> loadObservationGroups(
        ObservationQuery query, int groupType
    ) {
        RecordQueryContext context = query.context();
        return List.copyOf(listPatientMonitoringGroups(
            context.pid(), context.deptId(), groupType, List.of(), context.accountId()));
    }

    public record BalanceGroups(
        List<MonitoringGroupBetaPB> displayGroups, List<MonitoringGroupBetaPB> statsGroups
    ) {
        public BalanceGroups {
            displayGroups = List.copyOf(displayGroups);
            statsGroups = List.copyOf(statsGroups);
        }

        // 页面引流管的展示范围与统计范围可能不同，读数需覆盖两份分组。
        public List<String> recordCodes() {
            Stream<MonitoringGroupBetaPB> groups = statsGroups == displayGroups
                ? statsGroups.stream()
                : Stream.concat(statsGroups.stream(), displayGroups.stream());
            return groups.flatMap(group -> group.getParamList().stream())
                .map(MonitoringParamPB::getCode).distinct().toList();
        }

        public static BalanceGroups shared(List<MonitoringGroupBetaPB> groups) {
            List<MonitoringGroupBetaPB> layout = List.copyOf(groups);
            return new BalanceGroups(layout, layout);
        }
    }

    // 布局范围仅决定展示哪些引流管项目，统计分组始终覆盖完整读取范围。
    public BalanceGroups loadBalanceGroups(BalanceQuery query, RecordTimeRange layoutRange) {
        RecordQueryContext context = query.context();
        long pid = context.pid();
        if (pid <= 0) throw new IllegalArgumentException("pid must be positive");

        String deptId = context.deptId();
        List<String> statsTubeCodes = listTubeCodes(pid, query.readRange());
        List<String> displayTubeCodes = layoutRange.equals(query.readRange())
            ? statsTubeCodes : listTubeCodes(pid, layoutRange);
        Map<String, MonitoringParam> paramsByCode =
            deptMonMetaReader.listEffectiveMonitoringParams(deptId);
        List<MonitoringGroupPB> groups = loadPatientGroups(
            pid, deptId, MonEnums.GROUP_TYPE_BALANCE, context.accountId(), paramsByCode.keySet());
        List<MonitoringGroupBetaPB> displayGroups =
            toMonitoringGroupBetaPBs(deptId, displayTubeCodes, paramsByCode, groups);
        if (displayTubeCodes.equals(statsTubeCodes)) {
            return BalanceGroups.shared(displayGroups);
        }
        return new BalanceGroups(displayGroups,
            toMonitoringGroupBetaPBs(deptId, statsTubeCodes, paramsByCode, groups));
    }

    private List<String> listTubeCodes(long pid, RecordTimeRange range) {
        if (!enableDrainage) return List.of();
        return patientDrainageReader.listParamCodes(pid, range.startUtc(), range.endExclusiveUtc());
    }

    // 调用方已在当前事务取得本患者的观察项分组锁。
    @Transactional(propagation = Propagation.MANDATORY)
    public List<MonitoringGroupBetaPB> listPatientMonitoringGroupsWithLock(
        Long pid, String deptId, int groupType, List<String> tubeParamCodes, String accountId
    ) {
        if (pid == null || pid <= 0) throw new IllegalArgumentException("pid must be positive");

        Map<String, MonitoringParam> paramsByCode =
            deptMonMetaReader.listEffectiveMonitoringParams(deptId);
        List<MonitoringGroupPB> groups =
            loadPatientGroupsWithLock(pid, deptId, groupType, accountId, paramsByCode.keySet());
        return toMonitoringGroupBetaPBs(deptId, tubeParamCodes, paramsByCode, groups);
    }

    private List<MonitoringGroupPB> loadPatientGroups(
        long pid, String deptId, int groupType, String accountId, Set<String> paramCodes
    ) {
        return lockExecutor.execute(List.of(LockKeys.patientMonitoringGroups(pid)),
            () -> loadPatientGroupsWithLock(pid, deptId, groupType, accountId, paramCodes));
    }

    private List<MonitoringGroupPB> loadPatientGroupsWithLock(
        long pid, String deptId, int groupType, String accountId, Set<String> paramCodes
    ) {
        List<PatientMonitoringGroup> patientGroups = patientMonMetaReader.listActiveGroups(pid);
        if (patientGroups.isEmpty()) {
            PatientRecord patient = patientReader.findById(pid).orElse(null);
            if (patient == null || !Objects.equals(patient.getDeptId(), deptId)) {
                log.warn("无法初始化患者观察项分组：pid={}，deptId={}", pid, deptId);
                return List.of();
            }
            List<DeptMonitoringGroup> deptGroups = deptMonMetaReader.listActiveGroups(deptId);
            patientGroups = createPatientGroupBindings(pid, deptGroups, accountId,
                TimeUtils.getNowUtc());
        }
        List<Integer> deptGroupIds = patientGroups.stream()
            .map(PatientMonitoringGroup::getDeptMonitoringGroupId).toList();
        List<DeptMonitoringGroup> deptGroups =
            deptMonMetaReader.listGroupsByIdsAndTypeIncludingDeleted(deptGroupIds, groupType);
        return patientMonMetaReader.readMonitoringGroups(
            deptGroups, patientGroups, paramCodes::contains);
    }

    private List<MonitoringGroupBetaPB> toMonitoringGroupBetaPBs(
        String deptId, List<String> tubeParamCodes, Map<String, MonitoringParam> paramsByCode,
        List<MonitoringGroupPB> groups
    ) {
        return MonMapper.toMonitoringGroupBetaPBs(deptId, groups, paramsByCode,
            enableDrainage && tubeParamCodes != null ? tubeParamCodes : List.of(),
            enableDrainageParams ? tubeParamList : List.of());
    }

    public GenericResp updatePatientMonitoringGroup(String reqJson) {
        UpdatePatientMonitoringGroupReq req;
        try {
            req = ProtoUtils.parseJsonToProto(
                reqJson, UpdatePatientMonitoringGroupReq.newBuilder());
        } catch (Exception e) {
            log.error("解析患者观察项分组更新请求失败", e);
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED);
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND);
        }
        long pid = req.getPid();
        if (pid <= 0) {
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.PATIENT_NOT_FOUND);
        }

        String accountId = account.autoAcctId();
        StatusCode status = lockExecutor.execute(List.of(LockKeys.patientMonitoringGroups(pid)),
            () -> {
                LocalDateTime now = TimeUtils.getNowUtc();
                int deptGroupId = req.getMonitoringGroupId();
                List<MonitoringGroupParamPB> requestedParams = req.getParamsList();
                Map<String, Integer> requestedOrders = requestedParams.stream().collect(
                    Collectors.toMap(
                        MonitoringGroupParamPB::getCode, MonitoringGroupParamPB::getDisplayOrder));

                PatientRecord patient = patientReader.findById(pid).orElse(null);
                if (patient == null) return StatusCode.PATIENT_NOT_FOUND;

                DeptMonitoringGroup deptGroup = deptMonMetaReader
                    .findGroupByIdIncludingDeleted(deptGroupId).orElse(null);
                if (deptGroup == null) return StatusCode.MONITORING_GROUP_NOT_EXIST;
                if (!Objects.equals(patient.getDeptId(), deptGroup.getDeptId())) {
                    return StatusCode.PATIENT_DEPT_MISMATCH;
                }

                // 已绑定的历史组仍可编辑。首次建组仅接受当前有效科室组。
                PatientMonitoringGroup patientGroup = patientMonMetaReader
                    .findActiveGroupByDeptGroupId(pid, deptGroupId).orElse(null);
                if (patientGroup == null && !deptGroup.getIsDeleted()) {
                    List<PatientMonitoringGroup> patientGroups =
                        patientMonMetaReader.listActiveGroups(pid);
                    if (patientGroups.isEmpty()) {
                        List<DeptMonitoringGroup> deptGroups =
                            deptMonMetaReader.listActiveGroups(patient.getDeptId());
                        patientGroups = createPatientGroupBindings(pid, deptGroups, accountId, now);
                    }
                    patientGroup = patientGroups.stream()
                        .filter(group -> group.getDeptMonitoringGroupId() == deptGroupId)
                        .findFirst().orElse(null);
                }
                if (patientGroup == null) return StatusCode.PATIENT_MONITORING_GROUP_NOT_FOUND;

                List<DeptMonitoringGroupParam> deptParams =
                    deptMonMetaReader.listActiveGroupParams(deptGroupId);
                Map<String, Integer> deptOrders = deptParams.stream().collect(Collectors.toMap(
                        DeptMonitoringGroupParam::getMonitoringParamCode,
                        DeptMonitoringGroupParam::getDisplayOrder));
                int patientGroupId = patientGroup.getId();
                List<PatientMonitoringGroupParam> patientParams =
                    patientMonMetaReader.listActiveGroupParams(patientGroupId);

                if (requestedOrders.equals(deptOrders)) {
                    for (PatientMonitoringGroupParam param : patientParams) {
                        param.setIsDeleted(true);
                        param.setDeletedBy(accountId);
                        param.setDeletedAt(now);
                    }
                    patientGroupParamRepository.saveAll(patientParams);
                    return StatusCode.OK;
                }

                Map<String, PatientMonitoringGroupParam> patientParamsByCode =
                    patientParams.stream().collect(Collectors.toMap(
                        PatientMonitoringGroupParam::getMonitoringParamCode, param -> param));
                List<PatientMonitoringGroupParam> changedParams = new ArrayList<>();
                for (MonitoringGroupParamPB requested : requestedParams) {
                    String code = requested.getCode();
                    if (monEnums.isDrainageTubeParam(code)) continue;

                    PatientMonitoringGroupParam existing = patientParamsByCode.get(code);
                    if (existing == null) {
                        changedParams.add(PatientMonitoringGroupParam.builder()
                            .patientMonitoringGroupId(patientGroupId)
                            .monitoringParamCode(code)
                            .displayOrder(requested.getDisplayOrder())
                            .isDeleted(false)
                            .modifiedBy(accountId)
                            .modifiedAt(now)
                            .build());
                    } else if (!existing.getDisplayOrder().equals(requested.getDisplayOrder())) {
                        existing.setDisplayOrder(requested.getDisplayOrder());
                        existing.setModifiedBy(accountId);
                        existing.setModifiedAt(now);
                        changedParams.add(existing);
                    }
                }
                for (PatientMonitoringGroupParam param : patientParams) {
                    if (requestedOrders.containsKey(param.getMonitoringParamCode())) continue;
                    param.setIsDeleted(true);
                    param.setDeletedBy(accountId);
                    param.setDeletedAt(now);
                    changedParams.add(param);
                }
                if (!changedParams.isEmpty()) patientGroupParamRepository.saveAll(changedParams);
                return StatusCode.OK;
            }
        );
        return ReturnCodeUtils.genericResponse(statusCodeMsgList, status);
    }

    public GenericResp syncPatientMonitoringGroupsFromDept(String reqJson) {
        SyncPatientMonitoringGroupsFromDeptReq req;
        try {
            req = ProtoUtils.parseJsonToProto(reqJson,
                SyncPatientMonitoringGroupsFromDeptReq.newBuilder());
        } catch (Exception e) {
            log.error("解析患者观察项分组同步请求失败", e);
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED);
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND);
        }

        String deptId = req.getDeptId();
        List<Long> pids = patientReader.getAllPatientsInIcu(deptId).stream()
            .map(PatientRecord::getId).toList();
        for (long pid : pids) {
            syncPatientGroupsFromDept(pid, deptId, account.autoAcctId());
        }
        return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.OK);
    }

    private void syncPatientGroupsFromDept(long pid, String deptId, String accountId) {
        lockExecutor.execute(List.of(LockKeys.patientMonitoringGroups(pid)), () -> {
            PatientRecord patient = patientReader.findById(pid).orElse(null);
            if (patient == null || !Objects.equals(patient.getDeptId(), deptId)) return null;

            List<DeptMonitoringGroup> deptGroups = deptMonMetaReader.listActiveGroups(deptId);
            List<PatientMonitoringGroup> patientGroups = patientMonMetaReader.listActiveGroups(pid);
            Set<Integer> deptGroupIds = deptGroups.stream()
                .map(DeptMonitoringGroup::getId).collect(Collectors.toSet());
            Set<Integer> boundDeptGroupIds = patientGroups.stream()
                .map(PatientMonitoringGroup::getDeptMonitoringGroupId).collect(Collectors.toSet());
            List<Integer> patientGroupIds = patientGroups.stream()
                .map(PatientMonitoringGroup::getId).toList();
            boolean bindingsMatch = patientGroups.size() == deptGroupIds.size()
                && deptGroupIds.equals(boundDeptGroupIds);
            if (bindingsMatch && patientMonMetaReader
                .listActiveGroupParamsByGroupIds(patientGroupIds).isEmpty()) {
                return null;
            }

            LocalDateTime now = TimeUtils.getNowUtc();
            for (PatientMonitoringGroup group : patientGroups) {
                group.setIsDeleted(true);
                group.setDeletedBy(accountId);
                group.setDeletedAt(now);
            }
            // 先刷新旧绑定的软删除，再插入新绑定，释放有效绑定的唯一约束。
            if (!patientGroups.isEmpty()) patientGroupRepository.saveAllAndFlush(patientGroups);
            createPatientGroupBindings(pid, deptGroups, accountId, now);
            return null;
        });
    }

    private List<PatientMonitoringGroup> createPatientGroupBindings(
        long pid, List<DeptMonitoringGroup> deptGroups, String accountId, LocalDateTime now
    ) {
        if (deptGroups.isEmpty()) return List.of();

        List<PatientMonitoringGroup> patientGroups = deptGroups.stream()
            .map(deptGroup -> PatientMonitoringGroup.builder()
                .deptMonitoringGroupId(deptGroup.getId())
                .pid(pid)
                .isDeleted(false)
                .modifiedBy(accountId)
                .modifiedAt(now)
                .build())
            .toList();
        return patientGroupRepository.saveAll(patientGroups);
    }

    private final PatientMonMetaReader patientMonMetaReader;
    private final DeptMonMetaReader deptMonMetaReader;
    private final PatientReader patientReader;
    private final PatientMonitoringGroupRepository patientGroupRepository;
    private final PatientMonitoringGroupParamRepository patientGroupParamRepository;
    private final UserQuery userQuery;
    private final PatientDrainageReader patientDrainageReader;
    private final BalanceDisplayRangeResolver balanceDisplayRangeResolver;
    private final MonEnums monEnums;
    private final LockExecutor lockExecutor;
    private final List<String> statusCodeMsgList;
    private final List<MonitoringParamPB> tubeParamList;
    private final boolean enableDrainage;
    private final boolean enableDrainageParams;
}
