package com.jingyicare.jingyi_icis_engine.service.skincares.plans;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientSkincarePlanAttrsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientSkincarePlansReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincarePlanAttrPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincarePlanPB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareQueries;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareQueries.PlanRow;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareReadWindow;

/** 页面只读实时数据，主项和属性同一次联查，不开启写事务或获取业务锁。 */
@Service
@RequiredArgsConstructor
public class SkincarePlanReader {
    public List<PatientSkincarePlanPB> plans(GetPatientSkincarePlansReq req) {
        SkincareReadWindow window = SkincareReadWindow.resolve(patients, req.getPid(),
            req.getDeptId(), req.getQueryStartIso8601(), req.getQueryEndIso8601());
        List<PlanRow> rows = queries.plans(req.getId(), req.getDeptId(), req.getPid(),
            req.getSkincareTypeId(), req.getIsDeleted(), window.start(), window.end());
        Map<Long, PatientSkincarePlanPB.Builder> result = new LinkedHashMap<>();
        for (PlanRow row : rows) {
            PatientSkincarePlanPB.Builder item = result.computeIfAbsent(row.plan().getId(),
                id -> SkincarePlanMapper.toPlanPB(row.plan(), config.getZoneId()));
            if (row.attr() != null) item.addAttr(SkincarePlanMapper.toAttrPB(row.attr()));
        }
        return result.values().stream().map(PatientSkincarePlanPB.Builder::build).toList();
    }

    public List<PatientSkincarePlanAttrPB> attrs(GetPatientSkincarePlanAttrsReq req) {
        return queries.planAttrs(req.getId(), req.getPatientSkincarePlanId(),
            req.getSkincareAttrId(), req.getIsDeleted())
            .stream().map(SkincarePlanMapper::toAttrPB).toList();
    }

    private final SkincareQueries queries;
    private final Config config;
    private final PatientReader patients;
}
