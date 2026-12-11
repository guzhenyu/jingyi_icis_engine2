package com.jingyicare.jingyi_icis_engine.service.monitorings;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.*;
import com.jingyicare.jingyi_icis_engine.repository.users.DepartmentRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.testutils.*;
import com.jingyicare.jingyi_icis_engine.utils.*;

public class MonitoringServiceTests extends TestsBase {
    public MonitoringServiceTests(
        @Autowired MonitoringConfig monitoringConfig,
        @Autowired PatientMonMetaService patientMonMetaService,
        @Autowired DeptMonMetaService deptMonMetaService,
        @Autowired MonMetaService monMetaService,
        @Autowired MonitoringParamHistoryRepository monitoringParamHistoryRepo,
        @Autowired PatientMonitoringGroupRepository patientMonitoringGroupRepo,
        @Autowired PatientMonitoringGroupParamRepository patientMonitoringGroupParamRepo,
        @Autowired RbacDepartmentRepository rbacDepartmentRepo,
        @Autowired PatientRecordRepository patientRecordRepo
    ) {
        this.accountId = "admin";
        this.deptId = "10008";
        this.deptId2 = "10009";
        this.deptId3 = "10010";
        this.deptId4 = "10011";
        this.patientId = 501L;
        this.monitoringConfig = monitoringConfig;
        this.patientMonMetaService = patientMonMetaService;
        this.deptMonMetaService = deptMonMetaService;
        this.monMetaService = monMetaService;
        this.monitoringParamHistoryRepo = monitoringParamHistoryRepo;
        this.patientMonitoringGroupRepo = patientMonitoringGroupRepo;
        this.patientMonitoringGroupParamRepo = patientMonitoringGroupParamRepo;
        this.rbacDepartmentRepo = rbacDepartmentRepo;
        this.patientRecordRepo = patientRecordRepo;
    }

    @Test
    public void testMonitoringParams() {
        // 设置当前用户
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        // Q: 查询观察参数 (全局)
        String queryReqJson = ProtoUtils.protoToJson(GetMonitoringParamsReq.newBuilder().build());
        GetMonitoringParamsResp globalParamsResp = monMetaService.getMonitoringParams(queryReqJson);
        assertThat(globalParamsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // A: 新增观察参数 param10001 和 param10002
        AddMonitoringParamReq addParamReq1 = AddMonitoringParamReq.newBuilder()
            .setParam(
                MonitoringParamPB.newBuilder()
                    .setCode("test_param10001_in")
                    .setName("测试参数10001")
                    .setNameEn("Sample input")
                    .setCategory(3)
                    .setUiModalCode("sample-modal")
                    .setChartSign("circle")
                    .setDisplayOrder(2000)
                    .setValueMeta(
                        ValueMetaPB.newBuilder()
                            .setValueType(TypeEnumPB.FLOAT)
                            .setDecimalPlaces(2)
                            .setUnit("ml(毫升)")
                            .build())
                    .setBalanceType(MonEnums.BALANCE_TYPE_IN)
                    .build()
            )
            .build();
        String addReqJson1 = ProtoUtils.protoToJson(addParamReq1);
        GenericResp addResp1 = monMetaService.addMonitoringParam(addReqJson1);
        assertThat(addResp1.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        AddMonitoringParamReq addParamReq2 = AddMonitoringParamReq.newBuilder()
                .setParam(
                        MonitoringParamPB.newBuilder()
                                .setCode("test_param10002_in")
                                .setName("测试参数10002")
                                .setValueMeta(
                                        ValueMetaPB.newBuilder()
                                                .setValueType(TypeEnumPB.FLOAT)
                                                .setDecimalPlaces(2)
                                                .setUnit("ml(毫升)")
                                                .build())
                                .setBalanceType(1)
                                .build()
                )
                .build();
        String addReqJson2 = ProtoUtils.protoToJson(addParamReq2);
        GenericResp addResp2 = monMetaService.addMonitoringParam(addReqJson2);
        assertThat(addResp2.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        addResp2 = monMetaService.addMonitoringParam(addReqJson2);
        assertThat(addResp2.getRt().getCode()).isEqualTo(StatusCode.MONITORING_PARAM_CODE_EXIST.ordinal());

        addParamReq2 = AddMonitoringParamReq.newBuilder()
                .setParam(
                        MonitoringParamPB.newBuilder()
                                .setCode("test_param10003_in")
                                .setName("测试参数10003")
                                .setValueMeta(
                                        ValueMetaPB.newBuilder()
                                                .setValueType(TypeEnumPB.BOOL)
                                                .setUnit("")
                                                .build())
                                .setBalanceType(1)
                                .build()
                )
                .build();
        addReqJson2 = ProtoUtils.protoToJson(addParamReq2);
        addResp2 = monMetaService.addMonitoringParam(addReqJson2);
        assertThat(addResp2.getRt().getCode()).isEqualTo(StatusCode.MONITORING_PARAM_BALANCE_TYPE_VALUE_TYPE_NOT_MATCH.ordinal());

        // U: 更新观察项参数
        AddMonitoringParamReq updateParamReq = AddMonitoringParamReq.newBuilder()
                .setParam(
                        MonitoringParamPB.newBuilder()
                                .setCode("test_param10002_in")
                                .setName("测试参数10002")
                                .setValueMeta(
                                        ValueMetaPB.newBuilder()
                                                .setValueType(TypeEnumPB.FLOAT)
                                                .setDecimalPlaces(3)
                                                .setUnit("ml(毫升)")
                                                .build())
                                .setBalanceType(1)
                                .build()
                )
                .build();
        String updateReqJson = ProtoUtils.protoToJson(updateParamReq);
        GenericResp updateResp = monMetaService.updateMonitoringParam(updateReqJson);
        assertThat(updateResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        globalParamsResp = monMetaService.getMonitoringParams(queryReqJson);
        assertThat(globalParamsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(globalParamsResp.getParamsList()).filteredOn(
            param -> param.getCode().equals("test_param10001_in")).containsExactly(
                MonitoringParamPB.newBuilder()
                    .setCode("test_param10001_in")
                    .setName("测试参数10001")
                    .setValueMeta(addParamReq1.getParam().getValueMeta())
                    .setBalanceType(MonEnums.BALANCE_TYPE_IN)
                    .build());
        Integer decimalPlaces = null;
        for (MonitoringParamPB param : globalParamsResp.getParamsList()) {
            if (param.getCode().equals("test_param10002_in")) {
                decimalPlaces = param.getValueMeta().getDecimalPlaces();
                break;
            }
        }
        assertThat(decimalPlaces).isEqualTo(3);

        // D: 删除观察参数 param10002
        DeleteMonitoringParamReq deleteParamReq = DeleteMonitoringParamReq.newBuilder()
                .setCode("test_param10002_in")
                .build();
        String deleteReqJson = ProtoUtils.protoToJson(deleteParamReq);
        GenericResp deleteResp = deptMonMetaService.deleteMonitoringParam(deleteReqJson);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        deleteParamReq = DeleteMonitoringParamReq.newBuilder()
                .setCode("")
                .build();
        deleteReqJson = ProtoUtils.protoToJson(deleteParamReq);
        deleteResp = deptMonMetaService.deleteMonitoringParam(deleteReqJson);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.MONITORING_PARAM_CODE_EMPTY.ordinal());

        // U: 更新部门1的观察参数 dept-1 10001
        saveDepartmentFixture(deptId, false);
        UpdateDeptMonitoringParamReq updateDeptParamReq = UpdateDeptMonitoringParamReq.newBuilder()
            .setDepartmentId(deptId)
            .setCode("test_param10001_in")
            .setValueMeta(
                ValueMetaPB.newBuilder()
                    .setValueType(TypeEnumPB.FLOAT)
                    .setDecimalPlaces(1) // 修改小数位数
                    .setUnit("liters(升)") // 修改单位
                    .build())
            .build();
        String updateDeptReqJson = ProtoUtils.protoToJson(updateDeptParamReq);
        GenericResp updateDeptResp =
            deptMonMetaService.updateDeptMonitoringParam(updateDeptReqJson);
        assertThat(updateDeptResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        updateDeptParamReq = UpdateDeptMonitoringParamReq.newBuilder()
            .setDepartmentId(deptId)
            .setCode("test_param10001_in")
            .setValueMeta(
                ValueMetaPB.newBuilder()
                    .setValueType(TypeEnumPB.BOOL)
                    .build())
            .build();
        updateDeptReqJson = ProtoUtils.protoToJson(updateDeptParamReq);
        updateDeptResp = deptMonMetaService.updateDeptMonitoringParam(updateDeptReqJson);
        assertThat(updateDeptResp.getRt().getCode()).isEqualTo(StatusCode.MONITORING_PARAM_BALANCE_TYPE_VALUE_TYPE_NOT_MATCH.ordinal());

        // Q: 查询部门1观察参数
        String dept1QueryReqJson = ProtoUtils.protoToJson(GetMonitoringParamsReq.newBuilder()
                .setDepartmentId(deptId)
                .build());
        GetMonitoringParamsResp dept1ParamsResp =
            monMetaService.getMonitoringParams(dept1QueryReqJson);
        assertThat(dept1ParamsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(dept1ParamsResp.getParamsList()).filteredOn(
            param -> param.getCode().equals("test_param10001_in")).containsExactly(
                addParamReq1.getParam().toBuilder()
                    .setValueMeta(addParamReq1.getParam().getValueMeta().toBuilder()
                        .setDecimalPlaces(1).setUnit("liters(升)"))
                    .build());

        // Q: 查询观察参数test_param10001_in
        GetMonitoringParamReq getParamReq = GetMonitoringParamReq.newBuilder()
            .setParamCode("test_param10001_in")
            .build();
        String getParamReqJson = ProtoUtils.protoToJson(getParamReq);
        GetMonitoringParamResp getParamResp = monMetaService.getMonitoringParam(getParamReqJson);
        assertThat(getParamResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(getParamResp.getParam()).isEqualTo(
            addParamReq1.getParam().toBuilder().clearDisplayOrder().build());
        assertThat(getParamResp.getDeptParamList()).hasSize(1);
        assertThat(getParamResp.getDeptParam(0).getDeptId()).isEqualTo(deptId);
        assertThat(getParamResp.getDeptParam(0).getParam()).isEqualTo(
            addParamReq1.getParam().toBuilder()
                .clearNameEn()
                .clearDisplayOrder()
                .setValueMeta(addParamReq1.getParam().getValueMeta().toBuilder()
                    .setDecimalPlaces(1).setUnit("liters(升)"))
                .build());

        // Q: 查询部门2观察参数
        String dept2QueryReqJson = ProtoUtils.protoToJson(GetMonitoringParamsReq.newBuilder()
                .setDepartmentId(deptId2)
                .build());
        GetMonitoringParamsResp dept2ParamsResp =
            monMetaService.getMonitoringParams(dept2QueryReqJson);
        assertThat(dept2ParamsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // D: 删除观察参数 param10001 失败（存在部门个性化的观察参数）
        deleteParamReq = DeleteMonitoringParamReq.newBuilder()
                .setCode("test_param10001_in")
                .build();
        deleteReqJson = ProtoUtils.protoToJson(deleteParamReq);
        deleteResp = deptMonMetaService.deleteMonitoringParam(deleteReqJson);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.MONITORING_PARAM_HAS_DEPT_CONFIG.ordinal());

        // D: 删除个性化部门观察参数 dept-1 10001
        deleteParamReq = DeleteMonitoringParamReq.newBuilder()
                .setDepartmentId(deptId)
                .setCode("test_param10001_in")
                .build();
        deleteReqJson = ProtoUtils.protoToJson(deleteParamReq);
        deleteResp = deptMonMetaService.deleteMonitoringParam(deleteReqJson);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // D: 删除全局观察参数 param10001
        deleteParamReq = DeleteMonitoringParamReq.newBuilder()
                .setCode("test_param10001_in")
                .build();
        deleteReqJson = ProtoUtils.protoToJson(deleteParamReq);
        deleteResp = deptMonMetaService.deleteMonitoringParam(deleteReqJson);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // Q: 查询观察参数
        globalParamsResp = monMetaService.getMonitoringParams(queryReqJson);
        assertThat(globalParamsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        List<MonitoringParamHistory> paramHistories = monitoringParamHistoryRepo.findAll().stream()
            .filter(h -> h.getCode().equals("test_param10001_in") || h.getCode().equals("test_param10002_in"))
            .toList();
        assertThat(paramHistories).hasSize(6);  // 新增2条、更新2条、全局删除2条
    }


    @Test
    void rejectsParamOverrideForDeletedDepartment() {
        UsernamePasswordAuthenticationToken authentication =
            new UsernamePasswordAuthenticationToken(
                accountId, null, AuthorityUtils.createAuthorityList("ROLE_1"));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        monMetaService.initMonitoringParams();

        String deletedDeptId = "test-monitoring-override-deleted-dept";
        saveDepartmentFixture(deletedDeptId, true);
        String code = "test_param1_in";
        String updateJson = ProtoUtils.protoToJson(UpdateDeptMonitoringParamReq.newBuilder()
            .setDepartmentId(deletedDeptId).setCode(code)
            .setValueMeta(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT)));
        GenericResp response = deptMonMetaService.updateDeptMonitoringParam(updateJson);
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.DEPARTMENT_NOT_FOUND_VALUE);

        GetMonitoringParamResp param = monMetaService.getMonitoringParam(ProtoUtils.protoToJson(
            GetMonitoringParamReq.newBuilder().setParamCode(code)));
        assertThat(param.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(param.getDeptParamList()).extracting(DeptMonitoringParamPB::getDeptId)
            .doesNotContain(deletedDeptId);
    }

    @Test
    public void testDeptBalanceGroup() {
        // 设置当前用户
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
            new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        initDepartments();

        // Q: 查询部门 deptId2 的出入量分组
        String queryReqJson = ProtoUtils.protoToJson(GetDeptMonitoringGroupsReq.newBuilder()
            .setDepartmentId(deptId2)
            .setGroupType(MonEnums.GROUP_TYPE_BALANCE)
            .build());
        GetDeptMonitoringGroupsResp queryResp =
            deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).hasSize(3);

        // U: 更新部门deptId2的参数
        saveDepartmentFixture(deptId2, false);
        UpdateDeptMonitoringParamReq updateParamReq = UpdateDeptMonitoringParamReq.newBuilder()
            .setDepartmentId(deptId2)
            .setCode("test_param1_in")
            .setValueMeta(
                ValueMetaPB.newBuilder()
                    .setValueType(TypeEnumPB.FLOAT)
                    .setDecimalPlaces(5) // 修改小数位数
                    .setUnit("liters(升)") // 修改单位
                    .build())
            .build();
        String updateReqJson = ProtoUtils.protoToJson(updateParamReq);
        GenericResp updateResp = deptMonMetaService.updateDeptMonitoringParam(updateReqJson);
        assertThat(updateResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // Q: 查询部门 deptId2 的出入量分组 （确认DecimalPlaces已更改）
        queryResp = deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).hasSize(3);
        assertThat(queryResp.getMonitoringGroup(0).getParam(0).getValueMeta().getDecimalPlaces()).isEqualTo(5);

        // A: 出入量分组属于预设分组，新增出入量分组失败
        AddDeptMonitoringGroupReq addReq = AddDeptMonitoringGroupReq.newBuilder()
            .setDepartmentId(deptId2)
            .setName("新增分组")
            .setGroupType(MonEnums.GROUP_TYPE_BALANCE)
            .build();
        String addReqJson = ProtoUtils.protoToJson(addReq);
        IdResp addResp = deptMonMetaService.addDeptMonitoringGroup(addReqJson);
        assertThat(addResp.getRt().getCode()).isEqualTo(StatusCode.GROUP_TYPE_BALANCE_NOT_EDITABLE.ordinal());

        // 出入量分组属于预设分组，修改名称失败。
        UpdateDeptMonGroupNameReq renameReq = UpdateDeptMonGroupNameReq.newBuilder()
            .setId(queryResp.getMonitoringGroup(0).getId())
            .setName("改名后的分组")
            .build();
        GenericResp renameResp = deptMonMetaService.updateDeptMonitoringGroupName(
            ProtoUtils.protoToJson(renameReq));
        assertThat(renameResp.getRt().getCode())
            .isEqualTo(StatusCode.GROUP_TYPE_BALANCE_NOT_EDITABLE.getNumber());

        // D: 出入量分组属于预设分组，删除出入量分组失败
        IdReq deleteReq = IdReq.newBuilder()
            .setId(queryResp.getMonitoringGroup(0).getId())
            .build();
        String deleteReqJson = ProtoUtils.protoToJson(deleteReq);
        GenericResp deleteResp = deptMonMetaService.deleteDeptMonitoringGroup(deleteReqJson);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.GROUP_TYPE_BALANCE_NOT_EDITABLE.ordinal());

        // R: 出入量分组属于预设分组，调整次序失败
        ReorderDeptMonitoringGroupReq reorderReq = ReorderDeptMonitoringGroupReq.newBuilder()
            .setDepartmentId(deptId2)
            .addGroupOrder(
                MonitoringGroupOrder.newBuilder()
                .setMonitoringGroupId(queryResp.getMonitoringGroup(0).getId())
                .setDisplayOrder(10000)
                .build())
            .build();
        String reorderReqJson = ProtoUtils.protoToJson(reorderReq);
        GenericResp reorderResp = deptMonMetaService.reorderDeptMonitoringGroup(reorderReqJson);
        assertThat(reorderResp.getRt().getCode()).isEqualTo(StatusCode.GROUP_TYPE_BALANCE_NOT_EDITABLE.ordinal());

        // A: 新增分组入量参数成功 (test_param2_in)
        AddDeptMonitoringGroupParamReq addParamReq = AddDeptMonitoringGroupParamReq.newBuilder()
            .setDeptId(deptId2)
            .setDeptMonitoringGroupId(queryResp.getMonitoringGroup(0).getId()) // 入量分组 ID
            .setCode("test_param2_in")
            .build();
        String addParamReqJson = ProtoUtils.protoToJson(addParamReq);
        IdResp addParamResp = deptMonMetaService.addDeptMonitoringGroupParam(addParamReqJson);
        assertThat(addParamResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // A: 新增分组入量参数成功 (test_param5_in)
        addParamReq = AddDeptMonitoringGroupParamReq.newBuilder()
            .setDeptId(deptId2)
            .setDeptMonitoringGroupId(queryResp.getMonitoringGroup(0).getId())
            .setCode("test_param5_in")
            .build();
        addParamReqJson = ProtoUtils.protoToJson(addParamReq);
        addParamResp = deptMonMetaService.addDeptMonitoringGroupParam(addParamReqJson);
        assertThat(addParamResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // A: 新增分组入量参数 MONITORING_GROUP_PARAM_EXIST (test_param2_in)
        addParamReq = AddDeptMonitoringGroupParamReq.newBuilder()
            .setDeptId(deptId2)
            .setDeptMonitoringGroupId(queryResp.getMonitoringGroup(0).getId())
            .setCode("test_param2_in")
            .build();
        addParamReqJson = ProtoUtils.protoToJson(addParamReq);
        addParamResp = deptMonMetaService.addDeptMonitoringGroupParam(addParamReqJson);
        assertThat(addParamResp.getRt().getCode()).isEqualTo(StatusCode.MONITORING_GROUP_PARAM_EXIST.ordinal());

        // A: 新增分组入量参数 MONITORING_PARAM_CODE_NOT_EXIST (test_param10004_in)
        addParamReq = AddDeptMonitoringGroupParamReq.newBuilder()
            .setDeptId(deptId2)
            .setDeptMonitoringGroupId(queryResp.getMonitoringGroup(0).getId())
            .setCode("test_param10004_in") // 不存在的参数
            .build();
        addParamReqJson = ProtoUtils.protoToJson(addParamReq);
        addParamResp = deptMonMetaService.addDeptMonitoringGroupParam(addParamReqJson);
        assertThat(addParamResp.getRt().getCode()).isEqualTo(StatusCode.MONITORING_PARAM_CODE_NOT_EXIST.ordinal());

        // A: 新增入量分组出量参数 GROUP_PARAM_BALANCE_NOT_MATCH (test_param3_out)
        addParamReq = AddDeptMonitoringGroupParamReq.newBuilder()
            .setDeptId(deptId2)
            .setDeptMonitoringGroupId(queryResp.getMonitoringGroup(0).getId()) // 入量分组
            .setCode("test_param3_out") // 出量参数
            .build();
        addParamReqJson = ProtoUtils.protoToJson(addParamReq);
        addParamResp = deptMonMetaService.addDeptMonitoringGroupParam(addParamReqJson);
        assertThat(addParamResp.getRt().getCode()).isEqualTo(StatusCode.GROUP_PARAM_BALANCE_NOT_MATCH.ordinal());

        // A: 新增出量分组入量参数 GROUP_PARAM_BALANCE_NOT_MATCH (test_param1_in)
        addParamReq = AddDeptMonitoringGroupParamReq.newBuilder()
            .setDeptId(deptId2)
            .setDeptMonitoringGroupId(queryResp.getMonitoringGroup(1).getId()) // 出量分组
            .setCode("test_param1_in") // 入量参数
            .build();
        addParamReqJson = ProtoUtils.protoToJson(addParamReq);
        addParamResp = deptMonMetaService.addDeptMonitoringGroupParam(addParamReqJson);
        assertThat(addParamResp.getRt().getCode()).isEqualTo(StatusCode.GROUP_PARAM_BALANCE_NOT_MATCH.ordinal());

        // 确认入量分组参数位置
        queryResp = deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).hasSize(3);
        assertThat(queryResp.getMonitoringGroup(0).getParamList()).hasSize(6);
        assertThat(queryResp.getMonitoringGroup(0).getParam(0).getCode()).isEqualTo("test_param1_in");
        assertThat(queryResp.getMonitoringGroup(0).getParam(0).getDisplayOrder()).isEqualTo(1);
        assertThat(queryResp.getMonitoringGroup(0).getParam(1).getCode()).isEqualTo("intravenous_intake");
        assertThat(queryResp.getMonitoringGroup(0).getParam(1).getDisplayOrder()).isEqualTo(2);
        assertThat(queryResp.getMonitoringGroup(0).getParam(2).getCode()).isEqualTo("gastric_intake");
        assertThat(queryResp.getMonitoringGroup(0).getParam(2).getDisplayOrder()).isEqualTo(3);
        assertThat(queryResp.getMonitoringGroup(0).getParam(3).getCode()).isEqualTo("transfusion_intake");
        assertThat(queryResp.getMonitoringGroup(0).getParam(3).getDisplayOrder()).isEqualTo(4);
        assertThat(queryResp.getMonitoringGroup(0).getParam(4).getCode()).isEqualTo("test_param2_in");
        assertThat(queryResp.getMonitoringGroup(0).getParam(4).getDisplayOrder()).isEqualTo(5);
        assertThat(queryResp.getMonitoringGroup(0).getParam(5).getCode()).isEqualTo("test_param5_in");
        assertThat(queryResp.getMonitoringGroup(0).getParam(5).getDisplayOrder()).isEqualTo(6);

        List<MonitoringGroupBetaPB> otherGroups = queryResp.getMonitoringGroupList().subList(1, 3);
        // 仅提交部分入量参数，静脉入量保留原序号，与其他参数同序时按 ID 排序。
        ReorderDeptMonitoringGroupParamReq reorderParamReq =
            ReorderDeptMonitoringGroupParamReq.newBuilder()
            .setDeptId(deptId2)
            .addParamOrder(
                MonitoringGroupParamOrder.newBuilder()
                .setId(queryResp.getMonitoringGroup(0).getParam(2).getId())
                .setDisplayOrder(1)
                .build())
            .addParamOrder(
                MonitoringGroupParamOrder.newBuilder()
                .setId(queryResp.getMonitoringGroup(0).getParam(0).getId())
                .setDisplayOrder(2)
                .build())
            .build();
        String reorderParamReqJson = ProtoUtils.protoToJson(reorderParamReq);
        GenericResp reorderParamResp =
            deptMonMetaService.reorderDeptMonitoringGroupParam(reorderParamReqJson);
        assertThat(reorderParamResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        queryResp = deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).hasSize(3);
        assertThat(queryResp.getMonitoringGroup(0).getParamList()).hasSize(6);
        assertThat(queryResp.getMonitoringGroup(0).getParam(0).getCode()).isEqualTo("gastric_intake");
        assertThat(queryResp.getMonitoringGroup(0).getParam(0).getDisplayOrder()).isEqualTo(1);
        assertThat(queryResp.getMonitoringGroup(0).getParam(1).getCode()).isEqualTo("test_param1_in");
        assertThat(queryResp.getMonitoringGroup(0).getParam(1).getDisplayOrder()).isEqualTo(2);
        assertThat(queryResp.getMonitoringGroup(0).getParam(2).getCode()).isEqualTo("intravenous_intake");
        assertThat(queryResp.getMonitoringGroup(0).getParam(2).getDisplayOrder()).isEqualTo(3);
        assertThat(queryResp.getMonitoringGroup(0).getParamList())
            .extracting(MonitoringParamPB::getDisplayOrder).containsExactly(1, 2, 3, 4, 5, 6);
        assertThat(queryResp.getMonitoringGroupList().subList(1, 3))
            .containsExactlyElementsOf(otherGroups);

        // D: 删除分组入量参数
        IdReq deleteParamReq = IdReq.newBuilder()
            .setId(queryResp.getMonitoringGroup(0).getParam(0).getId())
            .build();
        String deleteParamReqJson = ProtoUtils.protoToJson(deleteParamReq);
        GenericResp deleteParamResp =
            deptMonMetaService.deleteDeptMonitoringGroupParam(deleteParamReqJson);
        assertThat(deleteParamResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // D: 删除分组入量参数
        deleteParamReq = IdReq.newBuilder()
            .setId(queryResp.getMonitoringGroup(0).getParam(2).getId())
            .build();
        deleteParamReqJson = ProtoUtils.protoToJson(deleteParamReq);
        deleteParamResp = deptMonMetaService.deleteDeptMonitoringGroupParam(deleteParamReqJson);

        queryResp = deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).hasSize(3);
        assertThat(queryResp.getMonitoringGroup(0).getParamList()).hasSize(4);
        assertThat(queryResp.getMonitoringGroup(0).getParam(0).getCode()).isEqualTo("test_param1_in");
        assertThat(queryResp.getMonitoringGroup(0).getParam(1).getCode()).isEqualTo("transfusion_intake");
        assertThat(queryResp.getMonitoringGroup(0).getParam(2).getCode()).isEqualTo("test_param2_in");
        assertThat(queryResp.getMonitoringGroup(0).getParam(3).getCode()).isEqualTo("test_param5_in");
    }

    @Test
    public void testDeptMonitoringGroup() {
        // 设置当前用户
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        initDepartments();

        // 查询部门deptId3的观察项分组
        String queryReqJson = ProtoUtils.protoToJson(GetDeptMonitoringGroupsReq.newBuilder()
                .setDepartmentId(deptId3)
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build());
        GetDeptMonitoringGroupsResp queryResp =
            deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).isEmpty(); // 初始化应该无分组

        // 新增观察项分组1
        AddDeptMonitoringGroupReq addReq = AddDeptMonitoringGroupReq.newBuilder()
                .setDepartmentId(deptId3)
                .setName("monitoring_group_1")
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build();
        String addReqJson = ProtoUtils.protoToJson(addReq);
        IdResp addResp = deptMonMetaService.addDeptMonitoringGroup(addReqJson);
        assertThat(addResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        int group1Id = addResp.getId();

        // 新增观察项分组2
        addReq = AddDeptMonitoringGroupReq.newBuilder()
                .setDepartmentId(deptId3)
                .setName("monitoring_group_2")
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build();
        addReqJson = ProtoUtils.protoToJson(addReq);
        addResp = deptMonMetaService.addDeptMonitoringGroup(addReqJson);
        assertThat(addResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        int group2Id = addResp.getId();

        // 查询新增后的观察项分组
        queryResp = deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).hasSize(2);
        assertThat(queryResp.getMonitoringGroup(0).getId()).isEqualTo(group1Id);
        assertThat(queryResp.getMonitoringGroup(1).getId()).isEqualTo(group2Id);
        String balanceQueryJson = ProtoUtils.protoToJson(GetDeptMonitoringGroupsReq.newBuilder()
            .setDepartmentId(deptId3).setGroupType(MonEnums.GROUP_TYPE_BALANCE).build());
        GetDeptMonitoringGroupsResp balanceBeforeReorder =
            deptMonMetaService.getDeptMonitoringGroups(balanceQueryJson);

        // 调整观察项分组次序
        ReorderDeptMonitoringGroupReq reorderReq = ReorderDeptMonitoringGroupReq.newBuilder()
                .setDepartmentId(deptId3)
                .addGroupOrder(MonitoringGroupOrder.newBuilder()
                        .setMonitoringGroupId(group1Id)
                        .setDisplayOrder(2)
                        .build())
                .addGroupOrder(MonitoringGroupOrder.newBuilder()
                        .setMonitoringGroupId(group2Id)
                        .setDisplayOrder(1)
                        .build())
                .build();
        String reorderReqJson = ProtoUtils.protoToJson(reorderReq);
        GenericResp reorderResp = deptMonMetaService.reorderDeptMonitoringGroup(reorderReqJson);
        assertThat(reorderResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // 查询调整次序后的观察项分组
        queryResp = deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).hasSize(2);
        assertThat(queryResp.getMonitoringGroup(0).getId()).isEqualTo(group2Id);
        assertThat(queryResp.getMonitoringGroup(1).getId()).isEqualTo(group1Id);

        // 只提交第二个分组，让两个分组同序。按 ID 打破并列后，序号从 1 重新编号。
        ReorderDeptMonitoringGroupReq tiedOrder = ReorderDeptMonitoringGroupReq.newBuilder()
            .setDepartmentId(deptId3)
            .addGroupOrder(MonitoringGroupOrder.newBuilder()
                .setMonitoringGroupId(group2Id).setDisplayOrder(2))
            .build();
        GenericResp tiedOrderResp = deptMonMetaService.reorderDeptMonitoringGroup(
            ProtoUtils.protoToJson(tiedOrder));
        assertThat(tiedOrderResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        queryResp = deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getMonitoringGroupList()).extracting(MonitoringGroupBetaPB::getId)
            .containsExactly(group1Id, group2Id);
        assertThat(queryResp.getMonitoringGroupList())
            .extracting(MonitoringGroupBetaPB::getDisplayOrder).containsExactly(1, 2);
        assertThat(deptMonMetaService.getDeptMonitoringGroups(balanceQueryJson))
            .isEqualTo(balanceBeforeReorder);

        // 删除观察项分组1
        IdReq deleteReq = IdReq.newBuilder()
                .setId(group1Id)
                .build();
        String deleteReqJson = ProtoUtils.protoToJson(deleteReq);
        GenericResp deleteResp = deptMonMetaService.deleteDeptMonitoringGroup(deleteReqJson);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // 删除观察项分组2
        deleteReq = IdReq.newBuilder()
                .setId(group2Id)
                .build();
        deleteReqJson = ProtoUtils.protoToJson(deleteReq);
        deleteResp = deptMonMetaService.deleteDeptMonitoringGroup(deleteReqJson);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // 确认观察项分组被删除
        queryResp = deptMonMetaService.getDeptMonitoringGroups(queryReqJson);
        assertThat(queryResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(queryResp.getMonitoringGroupList()).isEmpty();
    }

    @Test
    public void testPatientMonitoringParams() {
        // 设置当前用户
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        initDepartments();

        // 添加部门观察项分组group_x1(test_param1_in), group_x2(test_param3_out);
        AddDeptMonitoringGroupReq addGroupReq1 = AddDeptMonitoringGroupReq.newBuilder()
                .setDepartmentId(deptId4)
                .setName("group_x1")
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build();
        String addGroupReqJson1 = ProtoUtils.protoToJson(addGroupReq1);
        IdResp addGroupResp1 = deptMonMetaService.addDeptMonitoringGroup(addGroupReqJson1);
        assertThat(addGroupResp1.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        int groupX1Id = addGroupResp1.getId();

        AddDeptMonitoringGroupParamReq addGroupParamReq1 = AddDeptMonitoringGroupParamReq.newBuilder()
                .setDeptId(deptId4)
                .setDeptMonitoringGroupId(groupX1Id)
                .setCode("test_param1_in")
                .build();
        String addGroupParamReqJson1 = ProtoUtils.protoToJson(addGroupParamReq1);
        IdResp addGroupParamResp1 =
            deptMonMetaService.addDeptMonitoringGroupParam(addGroupParamReqJson1);
        assertThat(addGroupParamResp1.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        AddDeptMonitoringGroupReq addGroupReq2 = AddDeptMonitoringGroupReq.newBuilder()
                .setDepartmentId(deptId4)
                .setName("group_x2")
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build();
        String addGroupReqJson2 = ProtoUtils.protoToJson(addGroupReq2);
        IdResp addGroupResp2 = deptMonMetaService.addDeptMonitoringGroup(addGroupReqJson2);
        assertThat(addGroupResp2.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        int groupX2Id = addGroupResp2.getId();

        AddDeptMonitoringGroupParamReq addGroupParamReq2 = AddDeptMonitoringGroupParamReq.newBuilder()
                .setDeptId(deptId4)
                .setDeptMonitoringGroupId(groupX2Id)
                .setCode("test_param3_out")
                .build();
        String addGroupParamReqJson2 = ProtoUtils.protoToJson(addGroupParamReq2);
        IdResp addGroupParamResp2 =
            deptMonMetaService.addDeptMonitoringGroupParam(addGroupParamReqJson2);
        assertThat(addGroupParamResp2.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // 查询部门观察项分组 group_x1(test_param1_in), group_x2(test_param3_out) 是否符合预期
        String deptMonitoringGroupsReqJson = ProtoUtils.protoToJson(GetDeptMonitoringGroupsReq.newBuilder()
                .setDepartmentId(deptId4)
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build());
        GetDeptMonitoringGroupsResp deptMonitoringGroupsResp =
            deptMonMetaService.getDeptMonitoringGroups(deptMonitoringGroupsReqJson);
        assertThat(deptMonitoringGroupsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(deptMonitoringGroupsResp.getMonitoringGroupList()).hasSize(2);
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(0).getId()).isEqualTo(groupX1Id);
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(0).getParamList()).hasSize(1);
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(0).getParam(0).getCode()).isEqualTo("test_param1_in");
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(1).getId()).isEqualTo(groupX2Id);
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(1).getParamList()).hasSize(1);
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(1).getParam(0).getCode()).isEqualTo("test_param3_out");

        // 新增病人
        final LocalDateTime admissionTime = TimeUtils.getUtcFromLocalDateTime(
                TimeUtils.getLocalTime(2025, 7, 15, 0, 0), "UTC");
        PatientRecord patient = PatientTestUtils.newPatientRecord(patientId, 1 /*admission_status_in_icu*/, deptId4);
        patient.setHisAdmissionTime(admissionTime);
        patient.setAdmissionTime(admissionTime);
        patient = patientRecordRepo.save(patient);
        Long pid = patient.getId();

        // 查询病人观察项分组，预期与部门观察项分组一致，即 group_x1(test_param1_in), group_x2(test_param3_out)
        GetPatientMonitoringGroupsReq patientMonitoringGroupsReq = GetPatientMonitoringGroupsReq.newBuilder()
                .setPid(pid)
                .setDeptId(deptId4)
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build();
        String patientMonitoringGroupsReqJson = ProtoUtils.protoToJson(patientMonitoringGroupsReq);
        GetPatientMonitoringGroupsResp patientMonitoringGroupsResp =
            patientMonMetaService.getPatientMonitoringGroupsForNursingReport(
                patientMonitoringGroupsReqJson);
        assertThat(patientMonitoringGroupsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(patientMonitoringGroupsResp.getMonitoringGroupList()).hasSize(2);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(0).getId()).isEqualTo(groupX1Id);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(0).getParamList()).hasSize(1);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(0).getParam(0).getCode()).isEqualTo("test_param1_in");
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(1).getId()).isEqualTo(groupX2Id);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(1).getParamList()).hasSize(1);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(1).getParam(0).getCode()).isEqualTo("test_param3_out");

        // 将病人观察项分组 group_x1(test_param1_in) 改成 group_x1(test_param1_in, test_param2_in)
        UpdatePatientMonitoringGroupReq updatePatientGroupReq = UpdatePatientMonitoringGroupReq.newBuilder()
                .setPid(pid)
                .setMonitoringGroupId(groupX1Id) // group_x1 的 ID
                .addParams(MonitoringGroupParamPB.newBuilder().setCode("test_param1_in").setDisplayOrder(1).build())
                .addParams(MonitoringGroupParamPB.newBuilder().setCode("test_param2_in").setDisplayOrder(2).build())
                .build();
        String updatePatientGroupReqJson = ProtoUtils.protoToJson(updatePatientGroupReq);
        GenericResp updatePatientGroupResp =
            patientMonMetaService.updatePatientMonitoringGroup(updatePatientGroupReqJson);
        assertThat(updatePatientGroupResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // 更新部门观察项分组：删除group_x1, 新增group_x3(test_param4_out)
        IdReq deleteGroupReq = IdReq.newBuilder()
                .setId(groupX1Id)
                .build();
        String deleteGroupReqJson = ProtoUtils.protoToJson(deleteGroupReq);
        GenericResp deleteGroupResp =
            deptMonMetaService.deleteDeptMonitoringGroup(deleteGroupReqJson);
        assertThat(deleteGroupResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        AddDeptMonitoringGroupReq addGroupReq3 = AddDeptMonitoringGroupReq.newBuilder()
                .setDepartmentId(deptId4)
                .setName("group_x3")
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build();
        String addGroupReqJson3 = ProtoUtils.protoToJson(addGroupReq3);
        IdResp addGroupResp3 = deptMonMetaService.addDeptMonitoringGroup(addGroupReqJson3);
        assertThat(addGroupResp3.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        int groupX3Id = addGroupResp3.getId();

        AddDeptMonitoringGroupParamReq addGroupParamReq3 = AddDeptMonitoringGroupParamReq.newBuilder()
                .setDeptId(deptId4)
                .setDeptMonitoringGroupId(groupX3Id)
                .setCode("test_param4_out")
                .build();
        String addGroupParamReqJson3 = ProtoUtils.protoToJson(addGroupParamReq3);
        IdResp addGroupParamResp3 =
            deptMonMetaService.addDeptMonitoringGroupParam(addGroupParamReqJson3);
        assertThat(addGroupParamResp3.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // 查询部门观察项分组，预期为 group_x2(test_param3_out), group_x3(test_param4_out)
        deptMonitoringGroupsReqJson = ProtoUtils.protoToJson(GetDeptMonitoringGroupsReq.newBuilder()
                .setDepartmentId(deptId4)
                .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .build());
        deptMonitoringGroupsResp =
            deptMonMetaService.getDeptMonitoringGroups(deptMonitoringGroupsReqJson);
        assertThat(deptMonitoringGroupsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(deptMonitoringGroupsResp.getMonitoringGroupList()).hasSize(2);
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(0).getName()).isEqualTo("group_x2");
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(0).getParamList()).hasSize(1);
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(0).getParam(0).getCode()).isEqualTo("test_param3_out");
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(1).getName()).isEqualTo("group_x3");
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(1).getParamList()).hasSize(1);
        assertThat(deptMonitoringGroupsResp.getMonitoringGroup(1).getParam(0).getCode()).isEqualTo("test_param4_out");

        // 查询病人观察项分组，预期为 group_x1(test_param1_in, test_param2_in), group_x2(test_param3_out)
        patientMonitoringGroupsResp =
            patientMonMetaService.getPatientMonitoringGroupsForNursingReport(
                patientMonitoringGroupsReqJson);
        assertThat(patientMonitoringGroupsResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(patientMonitoringGroupsResp.getMonitoringGroupList()).hasSize(2);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(0).getId()).isEqualTo(groupX1Id);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(0).getParamList()).hasSize(2);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(0).getParam(0).getCode()).isEqualTo("test_param1_in");
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(0).getParam(1).getCode()).isEqualTo("test_param2_in");
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(1).getId()).isEqualTo(groupX2Id);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(1).getParamList()).hasSize(1);
        assertThat(patientMonitoringGroupsResp.getMonitoringGroup(1).getParam(0).getCode()).isEqualTo("test_param3_out");
    }

    private void initDepartments() {
        Map<String, RbacDepartment> deptMap = rbacDepartmentRepo.findAll().stream()
            .collect(Collectors.toMap(RbacDepartment::getDeptId, Function.identity()));
        for (String departmentId : List.of(deptId, deptId2, deptId3, deptId4)) {
            if (deptMap.containsKey(departmentId)) continue;
            RbacDepartment dept = new RbacDepartment();
            dept.setDeptId(departmentId);
            dept.setDeptName("dept-" + departmentId);
            rbacDepartmentRepo.save(dept);
        }

        monMetaService.initMonitoringParams();
        for (String departmentId : List.of(deptId, deptId2, deptId3, deptId4)) {
            lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(departmentId)), () -> {
                deptMonMetaService.initDept(departmentId);
                return null;
            });
        }
    }


    private void saveDepartmentFixture(String departmentId, boolean deleted) {
        Department department = new Department();
        department.setDeptId(departmentId);
        department.setName("监测测试科室 " + departmentId);
        department.setAbbreviation("监测");
        department.setHospitalName("测试医院");
        department.setIsDeleted(deleted);
        departmentFixtures.add(departmentRepository.save(department));
    }

    @AfterEach
    void clearDepartmentFixtures() {
        departmentRepository.deleteAll(departmentFixtures);
    }

    private final String accountId;
    private final String deptId;
    private final String deptId2;
    private final String deptId3;
    private final String deptId4;
    private final Long patientId;

    private final MonitoringConfig monitoringConfig;
    private final PatientMonMetaService patientMonMetaService;
    private final DeptMonMetaService deptMonMetaService;
    private final MonMetaService monMetaService;
    private final MonitoringParamHistoryRepository monitoringParamHistoryRepo;
    private final PatientMonitoringGroupRepository patientMonitoringGroupRepo;
    private final PatientMonitoringGroupParamRepository patientMonitoringGroupParamRepo;

    private final RbacDepartmentRepository rbacDepartmentRepo;
    private final PatientRecordRepository patientRecordRepo;
    private final List<Department> departmentFixtures = new ArrayList<>();
    @Autowired private DepartmentRepository departmentRepository;
    @Autowired private LockExecutor lockExecutor;
}
