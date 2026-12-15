package com.jingyicare.jingyi_icis_engine.service.overviews;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.overviews.OverviewGroup;
import com.jingyicare.jingyi_icis_engine.entity.overviews.OverviewParam;
import com.jingyicare.jingyi_icis_engine.entity.overviews.OverviewTemplate;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetOverviewDataReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetOverviewDataResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.overviews.OverviewGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.overviews.OverviewParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.overviews.OverviewTemplateRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class OverviewServiceTests extends TestsBase {
    @Test
    @Transactional
    void includesLastMinuteAndLeavesExactEndForNextShift() {
        LocalDateTime start = LocalDateTime.of(2025, 3, 9, 23, 0);
        LocalDateTime end = start.plusHours(1);
        long pid = patients.save(PatientTestUtils.newPatientRecord(
            8151L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT)).getId();
        OverviewTemplate template = templates.save(OverviewTemplate.builder()
            .deptId(DEPT).templateName("概览").createdBy("admin").createdAt(start)
            .displayOrder(1).isDeleted(false).build());
        OverviewGroup group = groups.save(OverviewGroup.builder()
            .templateId(template.getId()).groupName("生命体征").isBalanceGroup(false)
            .displayOrder(1).isDeleted(false).build());
        ValueMetaPB meta = ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT).build();
        params.save(OverviewParam.builder().groupId(group.getId()).paramCode(CODE)
            .paramName("心率").paramType(3).graphType(1).balanceTypeId(0)
            .valueMeta(ProtoUtils.encodeValueMeta(meta)).displayOrder(1).isDeleted(false).build());

        // 在分界点两侧按 PostgreSQL 的微秒精度构造不同值。
        records.saveAll(List.of(
            measurement(pid, start.minusNanos(1_000), 69),
            measurement(pid, start, 70),
            measurement(pid, end.minusMinutes(1), 71),
            measurement(pid, end.minusNanos(1_000), 72),
            measurement(pid, end, 73)));

        GetOverviewDataReq req = GetOverviewDataReq.newBuilder()
            .setPid(pid).setTemplateId(template.getId())
            .setQueryStartIso8601(TimeUtils.toIso8601String(start, "UTC"))
            .setQueryEndIso8601(TimeUtils.toIso8601String(end, "UTC")).build();
        GetOverviewDataResp resp = service.getOverviewData(ProtoUtils.protoToJson(req));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(resp.getData().getGroup(0).getParam(0).getTimeValueList())
            .extracting(point -> point.getValue().getFloatVal())
            .containsExactly(70f, 71f, 72f);
    }

    private PatientMonitoringRecord measurement(long pid, LocalDateTime time, float value) {
        MonitoringValuePB data = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        return PatientMonitoringRecord.builder()
            .pid(pid).deptId(DEPT).monitoringParamCode(CODE).effectiveTime(time)
            .paramValue(ProtoUtils.encodeMonitoringValue(data)).source("manual")
            .modifiedAt(time).build();
    }

    private static final String DEPT = "overview-time-range";
    private static final String CODE = "overview-hr";
    @Autowired private OverviewService service;
    @Autowired private PatientRecordRepository patients;
    @Autowired private OverviewTemplateRepository templates;
    @Autowired private OverviewGroupRepository groups;
    @Autowired private OverviewParamRepository params;
    @Autowired private PatientMonitoringRecordRepository records;
}
