package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.google.protobuf.Message;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrdersReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrdersResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderDetailsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderDetailsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrdersReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrdersResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StopNursingOrderReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateNursingExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingExeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing.NursingOrderTemplateReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/*
### HIS 同步 → 护嘱 → 排程
[medical_orders]
  ==(按白名单读取 HIS 医嘱)==>
[NursingOrderHisSync|nursing_orders]
  ==(新增或更新后，从同一事务读取有效护嘱)==>
[NursingOrderReader|nursing_orders, nursing_execution_records]
  ==(返回护嘱和已有执行记录)==>
[NursingOrderService]
  ==(挑出查询窗口内尚无执行记录的护嘱，调用排程)==>
[NursingOrderScheduler|nursing_execution_records]

### 接入主链的其他文件
[NursingOrderCommand|nursing_orders]
  ==(手工签发、停止或软删后，供后续详情查询读取)==>
[NursingOrderReader|nursing_orders, nursing_execution_records]

[NursingOrderScheduler|nursing_execution_records]
  ==(生成计划后，护士完成、更正、撤销或删除同一条记录)==>
[NursingExecutionCommand|nursing_execution_records]

[NursingOrderTemplateReader|nursing_order_templates, nursing_order_template_groups]
  ==(读取手工护嘱所属的历史分组)==>
[NursingOrderService]
  ==(合并分组、护嘱和执行记录)==>
[NursingOrderMapper]
  ==(组装响应)==> (返回护嘱详情)
*/
@Service
@Slf4j
public class NursingOrderService {
    public NursingOrderService(
        ProtoConfig protoConfig, UserQuery userQuery, SettingsStore settingsStore,
        PatientReader patientReader, NursingOrderLocks locks, NursingOrderHisSync hisSync,
        NursingOrderScheduler scheduler, NursingOrderTemplateReader templateReader,
        NursingOrderReader reader, NursingOrderMapper mapper, NursingOrderCommand orderCommand,
        NursingExecutionCommand executionCommand
    ) {
        this.statusMessages = protoConfig.getConfig().getText().getStatusCodeMsgList();
        this.zoneId = protoConfig.getConfig().getZoneId();
        this.userQuery = userQuery;
        this.settingsStore = settingsStore;
        this.patientReader = patientReader;
        this.locks = locks;
        this.hisSync = hisSync;
        this.scheduler = scheduler;
        this.templateReader = templateReader;
        this.reader = reader;
        this.mapper = mapper;
        this.orderCommand = orderCommand;
        this.executionCommand = executionCommand;
    }

    public GetNursingOrderDetailsResp getNursingOrderDetails(String json) {
        GetNursingOrderDetailsReq req = parse(json, GetNursingOrderDetailsReq.newBuilder());
        GetNursingOrderDetailsResp.Builder result = GetNursingOrderDetailsResp.newBuilder();
        if (req == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return result.setRt(code(StatusCode.ACCOUNT_NOT_FOUND)).build();
        if (req.getPid() <= 0) return result.setRt(code(StatusCode.PATIENT_NOT_FOUND)).build();

        LocalDateTime queryStartUtc =
            TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        LocalDateTime requestEndUtc = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        if (queryStartUtc == null || requestEndUtc == null) {
            return result.setRt(code(StatusCode.INVALID_TIME_RANGE)).build();
        }
        // 保留既有分钟窗口边界，排程规则在独立阶段调整。
        LocalDateTime queryEndUtc = requestEndUtc.minusMinutes(1);
        return locks.forPatientWithFrequencies(req.getPid(), () -> {
            PatientRecord patient = patientReader.findById(req.getPid()).orElse(null);
            if (patient == null) return result.setRt(code(StatusCode.PATIENT_NOT_FOUND)).build();
            StatusCode syncStatus = hisSync.sync(patient, account.autoAcctId());
            if (syncStatus != StatusCode.OK) return result.setRt(code(syncStatus)).build();

            List<NursingOrder> orders = reader.readActiveOrders(patient.getId());
            if (orders.isEmpty()) return result.setRt(code(StatusCode.OK)).build();
            ShiftSettingsPB settings = settingsStore.getShiftSettingsPB(patient.getDeptId());
            List<Long> orderIds = orders.stream().map(NursingOrder::getId).toList();
            LocalDateTime firstShift =
                ShiftDayResolver.getShiftDayStartUtc(settings, queryStartUtc, zoneId);
            LocalDateTime lastShift =
                ShiftDayResolver.getShiftDayStartUtc(settings, queryEndUtc, zoneId)
                    .plusDays(1).minusMinutes(1);
            Map<Long, List<NursingExecutionRecord>> recordMap =
                reader.readExecutionsByOrder(orderIds, firstShift, lastShift);
            List<NursingOrder> unplanned = orders.stream()
                .filter(order -> !recordMap.containsKey(order.getId()))
                .toList();
            boolean inIcu = patient.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_ADMITTED;
            recordMap.putAll(scheduler.schedule(
                account.autoAcctId(), unplanned, settings, queryStartUtc, queryEndUtc, inIcu));

            List<NursingOrder> hisOrders = new ArrayList<>();
            List<NursingOrder> templateOrders = new ArrayList<>();
            for (NursingOrder order : orders) {
                if (NursingOrderEnums.isHisSynced(order)) {
                    hisOrders.add(order);
                } else if (order.getOrderTemplateId() != null) {
                    templateOrders.add(order);
                }
            }
            Set<Integer> templateIds = templateOrders.stream()
                .map(NursingOrder::getOrderTemplateId).collect(Collectors.toSet());
            NursingOrderTemplateReader.HistoricalGroups historical =
                templateReader.readHistoricalGroups(templateIds);
            Map<Integer, List<NursingOrder>> ordersByGroup = new HashMap<>();
            for (NursingOrder order : templateOrders) {
                Integer groupId = historical.groupIdByTemplateId().get(order.getOrderTemplateId());
                if (groupId != null) {
                    ordersByGroup.computeIfAbsent(groupId, key -> new ArrayList<>()).add(order);
                }
            }
            return result.setRt(code(StatusCode.OK))
                .addAllGroup(mapper.toNursingOrderGroupsPB(
                    historical.groups(), ordersByGroup, hisOrders, recordMap,
                    queryStartUtc, queryEndUtc))
                .build();
        });
    }

    public GetNursingOrdersResp getNursingOrders(String json) {
        GetNursingOrdersReq req = parse(json, GetNursingOrdersReq.newBuilder());
        GetNursingOrdersResp.Builder result = GetNursingOrdersResp.newBuilder();
        if (req == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return result.setRt(code(StatusCode.ACCOUNT_NOT_FOUND)).build();
        if (req.getPid() <= 0) return result.setRt(code(StatusCode.PATIENT_NOT_FOUND)).build();

        return locks.forPatientWithFrequencies(req.getPid(), () -> {
            PatientRecord patient = patientReader.findById(req.getPid()).orElse(null);
            if (patient == null) return result.setRt(code(StatusCode.PATIENT_NOT_FOUND)).build();
            StatusCode syncStatus = hisSync.sync(patient, account.autoAcctId());
            if (syncStatus != StatusCode.OK) return result.setRt(code(syncStatus)).build();

            List<NursingOrderPB> orders = reader.readActiveOrders(req.getPid()).stream()
                .map(order -> mapper.toNursingOrderPB(order, List.of()))
                .sorted(Comparator.comparing(NursingOrderPB::getOrderTimeIso8601))
                .toList();
            return result.setRt(code(StatusCode.OK)).addAllOrder(orders).build();
        });
    }

    public GetNursingOrderResp getNursingOrder(String json) {
        GetNursingOrderReq req = parse(json, GetNursingOrderReq.newBuilder());
        GetNursingOrderResp.Builder result = GetNursingOrderResp.newBuilder();
        if (req == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        NursingOrder order = reader.findActiveOrder(req.getId()).orElse(null);
        if (order == null) return result.setRt(code(StatusCode.NURSING_ORDER_NOT_EXISTS)).build();
        if (patientReader.findById(order.getPid()).isEmpty()) {
            return result.setRt(code(StatusCode.PATIENT_NOT_FOUND)).build();
        }
        LocalDateTime startUtc = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        LocalDateTime endUtc = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        if (startUtc == null || endUtc == null) {
            return result.setRt(code(StatusCode.INVALID_TIME_RANGE)).build();
        }
        List<NursingExeRecordPB> executions = reader.readActiveExecutions(
                order.getId(), startUtc, endUtc.minusMinutes(1)).stream()
            .map(mapper::toNursingExecutionPB)
            .toList();
        return result.setRt(code(StatusCode.OK))
            .setOrder(mapper.toNursingOrderPB(order, executions))
            .build();
    }

    public AddNursingOrdersResp addNursingOrders(String json) {
        AddNursingOrdersReq req = parse(json, AddNursingOrdersReq.newBuilder());
        AddNursingOrdersResp.Builder result = AddNursingOrdersResp.newBuilder();
        if (req == null) return result.setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return result.setRt(code(StatusCode.ACCOUNT_NOT_FOUND)).build();
        Pair<StatusCode, List<Long>> issued = orderCommand.issue(req, account.autoAcctId());
        return result.setRt(code(issued.getFirst())).addAllId(issued.getSecond()).build();
    }

    public GenericResp stopNursingOrder(String json) {
        StopNursingOrderReq req = parse(json, StopNursingOrderReq.newBuilder());
        if (req == null) return generic(StatusCode.PARSE_JSON_FAILED);
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return generic(StatusCode.ACCOUNT_NOT_FOUND);
        return generic(orderCommand.stop(req, account.autoAcctId()));
    }

    public GenericResp deleteNursingOrder(String json) {
        DeleteNursingOrderReq req = parse(json, DeleteNursingOrderReq.newBuilder());
        if (req == null) return generic(StatusCode.PARSE_JSON_FAILED);
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return generic(StatusCode.ACCOUNT_NOT_FOUND);
        return generic(orderCommand.delete(req, account.autoAcctId()));
    }

    public GenericResp updateNursingExeRecord(String json) {
        UpdateNursingExeRecordReq req = parse(json, UpdateNursingExeRecordReq.newBuilder());
        if (req == null) return generic(StatusCode.PARSE_JSON_FAILED);
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return generic(StatusCode.ACCOUNT_NOT_FOUND);
        return generic(executionCommand.update(req, account.autoAcctId()));
    }

    public GenericResp deleteNursingExeRecord(String json) {
        DeleteNursingExeRecordReq req = parse(json, DeleteNursingExeRecordReq.newBuilder());
        if (req == null) return generic(StatusCode.PARSE_JSON_FAILED);
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return generic(StatusCode.ACCOUNT_NOT_FOUND);
        return generic(executionCommand.delete(req.getId(), account.autoAcctId()));
    }

    private static <T extends Message> T parse(String json, Message.Builder builder) {
        try {
            return ProtoUtils.parseJsonToProto(json, builder);
        } catch (IOException | RuntimeException e) {
            log.error("无法解析护嘱请求", e);
            return null;
        }
    }

    private GenericResp generic(StatusCode status) {
        return ReturnCodeUtils.genericResponse(code(status));
    }

    private ReturnCode code(StatusCode status) {
        return ReturnCodeUtils.getReturnCode(statusMessages, status);
    }

    private final List<String> statusMessages;
    private final String zoneId;
    private final UserQuery userQuery;
    private final SettingsStore settingsStore;
    private final PatientReader patientReader;
    private final NursingOrderLocks locks;
    private final NursingOrderHisSync hisSync;
    private final NursingOrderScheduler scheduler;
    private final NursingOrderTemplateReader templateReader;
    private final NursingOrderReader reader;
    private final NursingOrderMapper mapper;
    private final NursingOrderCommand orderCommand;
    private final NursingExecutionCommand executionCommand;
}
