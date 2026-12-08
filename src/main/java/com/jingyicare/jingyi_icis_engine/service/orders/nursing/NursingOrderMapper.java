package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplateGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingExeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplateGroupPB;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
class NursingOrderMapper {
    NursingOrderMapper(ProtoConfig protoConfig, UserQuery userQuery) {
        this.zoneId = protoConfig.getConfig().getZoneId();
        this.userQuery = userQuery;
    }

    List<NursingOrderTemplateGroupPB> toNursingOrderGroupsPB(
        List<NursingOrderTemplateGroup> groups,
        Map<Integer, List<NursingOrder>> groupOrderMap,
        List<NursingOrder> hisOrders,
        Map<Long, List<NursingExecutionRecord>> recordMap,
        LocalDateTime queryStartUtc, LocalDateTime queryStopUtc
    ) {
        List<NursingOrderTemplateGroupPB> groupPbList = new ArrayList<>();

        List<NursingOrderPB> hisOrderPbList = buildNursingOrderPbList(
            hisOrders, recordMap, queryStartUtc, queryStopUtc);
        if (!hisOrderPbList.isEmpty()) {
            groupPbList.add(NursingOrderTemplateGroupPB.newBuilder()
                .setId(NursingOrderEnums.HIS_ORDER_TEMPLATE_ID)
                .setName(NursingOrderEnums.HIS_ORDER_GROUP_NAME)
                .setDisplayOrder(0)
                .addAllNursingOrder(hisOrderPbList)
                .build());
        }

        List<NursingOrderTemplateGroupPB> templateGroupPbList = new ArrayList<>();

        for (NursingOrderTemplateGroup group : groups) {
            List<NursingOrder> orders = groupOrderMap.get(group.getId());
            if (orders == null) continue;
            List<NursingOrderPB> orderPbList = buildNursingOrderPbList(
                orders, recordMap, queryStartUtc, queryStopUtc);
            if (orderPbList.isEmpty()) continue;
            templateGroupPbList.add(NursingOrderTemplateGroupPB.newBuilder()
                .setId(group.getId())
                .setName(group.getName())
                .setDisplayOrder(group.getDisplayOrder())
                .addAllNursingOrder(orderPbList)
                .build());
        }

        groupPbList.addAll(templateGroupPbList.stream()
            .sorted(Comparator.comparing(NursingOrderTemplateGroupPB::getDisplayOrder))
            .toList());
        return groupPbList;
    }

    private List<NursingOrderPB> buildNursingOrderPbList(
        List<NursingOrder> orders,
        Map<Long, List<NursingExecutionRecord>> recordMap,
        LocalDateTime queryStartUtc, LocalDateTime queryStopUtc
    ) {
        List<NursingOrderPB> orderPbList = new ArrayList<>();
        for (NursingOrder order : orders) {
            if (Boolean.TRUE.equals(order.getIsDeleted())) continue;

            List<NursingExeRecordPB> recordPbList = recordMap.getOrDefault(order.getId(), List.of())
                .stream()
                .filter(record -> !Boolean.TRUE.equals(record.getIsDeleted()))
                .filter(record -> !record.getPlanTime().isBefore(queryStartUtc)
                    && !record.getPlanTime().isAfter(queryStopUtc))
                .map(this::toNursingExecutionPB)
                .sorted(Comparator.comparing(NursingExeRecordPB::getPlanTimeIso8601))
                .toList();
            if (recordPbList.isEmpty()) continue;

            orderPbList.add(toNursingOrderPB(order, recordPbList));
        }
        return orderPbList.stream()
            .sorted(Comparator.comparing(NursingOrderPB::getOrderTimeIso8601))
            .toList();
    }

    static NursingOrder toNursingOrderEntity(
        NursingOrderPB input, PatientRecord patient, String actor, LocalDateTime nowUtc,
        LocalDateTime orderTime, LocalDateTime stopTime
    ) {
        return NursingOrder.builder()
            .pid(patient.getId())
            .deptId(patient.getDeptId())
            .orderTemplateId(input.getOrderTemplateId())
            .name(input.getName())
            .durationType(input.getDurationType())
            .medicationFreqCode(input.getMedicationFreqCode())
            .orderBy(actor)
            .orderTime(orderTime)
            .stopBy(stopTime == null ? null : actor)
            .stopTime(stopTime)
            .note(input.getNote())
            .isDeleted(false)
            .modifiedBy(actor)
            .modifiedAt(nowUtc)
            .build();
    }

    NursingOrderPB toNursingOrderPB(NursingOrder order, List<NursingExeRecordPB> records) {
        boolean hisSynced = NursingOrderEnums.isHisSynced(order);
        return NursingOrderPB.newBuilder()
            .setId(order.getId())
            .setOrderTemplateId(order.getOrderTemplateId() == null ?
                NursingOrderEnums.HIS_ORDER_TEMPLATE_ID : order.getOrderTemplateId())
            .setName(emptyIfNull(order.getName()))
            .setDurationType(order.getDurationType() == null ? 0 : order.getDurationType())
            .setMedicationFreqCode(emptyIfNull(order.getMedicationFreqCode()))
            .setOrderBy(getAccountDisplayName(order.getOrderBy(), hisSynced))
            .setOrderTimeIso8601(TimeUtils.toIso8601String(order.getOrderTime(), zoneId))
            .setStopBy(getAccountDisplayName(order.getStopBy(), hisSynced))
            .setStopTimeIso8601(TimeUtils.toIso8601String(order.getStopTime(), zoneId))
            .setNote(emptyIfNull(order.getNote()))
            .addAllExeRecord(records)
            .build();
    }

    NursingExeRecordPB toNursingExecutionPB(NursingExecutionRecord record) {
        return NursingExeRecordPB.newBuilder()
            .setId(record.getId())
            .setNursingOrderId(record.getNursingOrderId())
            .setPlanTimeIso8601(TimeUtils.toIso8601String(record.getPlanTime(), zoneId))
            .setCompletedBy(emptyIfNull(record.getCompletedBy()))
            .setCompletedTimeIso8601(TimeUtils.toIso8601String(record.getCompletedTime(), zoneId))
            .setNote(emptyIfNull(record.getNote()))
            .build();
    }

    private String getAccountDisplayName(String accountRef, boolean hisSynced) {
        if (StrUtils.isBlank(accountRef)) return "";
        if (hisSynced) return accountRef;
        String accountName = userQuery.getNameByAutoId(accountRef);
        return StrUtils.isBlank(accountName) ? accountRef : accountName;
    }

    private static String emptyIfNull(String value) {
        return value == null ? "" : value;
    }

    private final String zoneId;
    private final UserQuery userQuery;
}
