package com.jingyicare.jingyi_icis_engine.service.reports.ah2report;

import java.time.LocalDateTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.Ah2PageDataPB;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

/**
 * 安徽二院 AH2 写入旧护理单缓存的入口。迁移到 patient_snapshots 时，
 * 在报表模块内同步切换缓存读取、写入和失效，继续使用同一患者的事务与锁约定。
 */
@Component
public class Ah2NursingReportCacheService {
    public Ah2NursingReportCacheService(
        @Autowired PatientNursingReportRepository pnrRepo
    ) {
        this.pnrRepo = pnrRepo;
    }

    // 调用方在刷新当天数据的事务中持有患者护理单锁。
    @Transactional(propagation = Propagation.MANDATORY)
    public void updateLastProcessedAt(
        Long pid, LocalDateTime effectiveTimeMidnight, Ah2PageDataPB dataPb, LocalDateTime lastProcessedAt
    ) {
        PatientNursingReport pnr = pnrRepo.findByPidAndEffectiveTimeMidnight(pid, effectiveTimeMidnight).orElse(null);
        if (pnr == null) {
            pnr = new PatientNursingReport();
            pnr.setPid(pid);
            pnr.setEffectiveTimeMidnight(effectiveTimeMidnight);
        }
        String dataPbStr = ProtoUtils.encodeAh2PageData(dataPb);
        pnr.setDataPb(dataPbStr);
        pnr.setLastProcessedAt(lastProcessedAt);
        pnrRepo.save(pnr);
    }

    private final PatientNursingReportRepository pnrRepo;
}
