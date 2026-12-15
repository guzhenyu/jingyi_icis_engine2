package com.jingyicare.jingyi_icis_engine.service;

import java.util.List;

import javax.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.DepartmentPB;
import com.jingyicare.jingyi_icis_engine.service.certs.CertificateService;
import com.jingyicare.jingyi_icis_engine.service.doctors.DoctorConfig;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.BgaMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaService;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.OrderMetaInitializer;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientConfig;
import com.jingyicare.jingyi_icis_engine.service.users.DepartmentCommand;
import com.jingyicare.jingyi_icis_engine.service.users.UserConfig;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.LogUtils;

@Service
@Slf4j
public class SystemInitializer {
    public SystemInitializer(
        ConfigurableApplicationContext context,
        @Autowired ConfigProtoService configProtoService,
        @Autowired UserConfig userConfig,
        @Autowired UserQuery userQuery,
        @Autowired DepartmentCommand departmentCommand,
        @Autowired PatientConfig patientConfig,
        @Autowired OrderMetaInitializer orderMetaInitializer,
        @Autowired MonMetaService monMetaService,
        @Autowired BgaMetaService bgaMetaService,
        @Autowired DoctorConfig doctorConfig,
        @Autowired LisMetaService lisMetaService,
        @Autowired CertificateService certificateService
    ) {
        this.context = context;
        this.config = configProtoService.getConfig();
        this.userConfig = userConfig;
        this.userQuery = userQuery;
        this.departmentCommand = departmentCommand;
        this.patientConfig = patientConfig;
        this.orderMetaInitializer = orderMetaInitializer;
        this.monMetaService = monMetaService;
        this.bgaMetaService = bgaMetaService;
        this.doctorConfig = doctorConfig;
        this.lisMetaService = lisMetaService;
        this.certificateService = certificateService;
    }

    @PostConstruct
    public void init() {
        certificateService.validatePreInitializationOrThrow();
        log.info("Deployment certificate and ICIS department scope inputs checked");

        monMetaService.initMonitoringParams();
        userConfig.initialize();
        orderMetaInitializer.initialize();
        doctorConfig.initialize();
        lisMetaService.initialize();

        // 初始化部门数据
        List<DepartmentPB> allDepts = userQuery.getAllDepartments();
        for (DepartmentPB deptPb : allDepts) {
            StatusCode statusCode = departmentCommand.initDept(
                deptPb.getDeptId(), UserQuery.SYSTEM_ACCOUNT_ID);
            if (statusCode != StatusCode.OK) {
                throw new IllegalStateException(
                    "科室初始化失败：" + deptPb.getDeptId() + ", " + statusCode);
            }
        }
        log.info("Init system");

        if (StatusCode.LAST_CODE.getNumber() != config.getText().getStatusCodeMsgCount()) {
            log.error("StatusCode count mismatch: " + StatusCode.LAST_CODE.getNumber() +
                " v.s. " + config.getText().getStatusCodeMsgCount());
            LogUtils.flushAndQuit(context);
        }
        checkConfigProto();
        userConfig.checkIntegrity();
        patientConfig.checkIntegrity();
        try {
            monMetaService.validateStartupConfig();
            bgaMetaService.validateStartupConfig();
        } catch (IllegalStateException e) {
            log.error("{}", e.getMessage());
            LogUtils.flushAndQuit(context);
        }
        doctorConfig.checkIntegrity();
        log.info("Checking system consistency");

        userConfig.refresh();
        doctorConfig.refresh();
        log.info("Refreshed system");

        certificateService.validateStartupOrThrow();
        log.info("Certificate and ICIS department scope checked");
    }

    private void checkConfigProto() {
        if (config.getShift().getDefaultSetting().getShiftCount() <= 0) {
            log.error("Shift is not set, count(shift) == 0");
            LogUtils.flushAndQuit(context);
        }

        // todo(guzhenyu): 校验班次配置的合法性
    }

    private ConfigurableApplicationContext context;
    private Config config;
    private UserConfig userConfig;
    private UserQuery userQuery;
    private DepartmentCommand departmentCommand;
    private PatientConfig patientConfig;
    private final OrderMetaInitializer orderMetaInitializer;
    private final MonMetaService monMetaService;
    private final BgaMetaService bgaMetaService;
    private DoctorConfig doctorConfig;
    private final LisMetaService lisMetaService;
    private CertificateService certificateService;
}
