package com.jingyicare.jingyi_icis_engine.service.skincares.records;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientSkincareRecordAttrsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientSkincareRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincareRecordAttrPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincareRecordPB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareQueries;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareQueries.RecordRow;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareReadWindow;

/** 页面只读实时数据，主项和属性同一次联查，不开启写事务或获取业务锁。 */
@Service
@RequiredArgsConstructor
public class SkincareRecordReader {
    public List<PatientSkincareRecordPB> records(GetPatientSkincareRecordsReq req) {
        SkincareReadWindow window = SkincareReadWindow.resolve(patients, req.getPid(),
            req.getDeptId(), req.getQueryStartIso8601(), req.getQueryEndIso8601());
        List<RecordRow> rows = queries.records(req.getId(), req.getDeptId(), req.getPid(),
            req.getPatientSkincarePlanId(), req.getIsDeleted(), window.start(), window.end());
        Map<Long, PatientSkincareRecordPB.Builder> result = new LinkedHashMap<>();
        for (RecordRow row : rows) {
            PatientSkincareRecordPB.Builder item = result.computeIfAbsent(row.record().getId(),
                id -> SkincareRecordMapper.toRecordPB(row.record(), config.getZoneId()));
            if (row.attr() != null) item.addAttr(SkincareRecordMapper.toAttrPB(row.attr()));
        }
        return result.values().stream().map(PatientSkincareRecordPB.Builder::build).toList();
    }

    public List<PatientSkincareRecordAttrPB> attrs(GetPatientSkincareRecordAttrsReq req) {
        return queries.recordAttrs(req.getId(), req.getPatientSkincareRecordId(),
            req.getSkincareAttrId(), req.getIsDeleted())
            .stream().map(SkincareRecordMapper::toAttrPB).toList();
    }

    private final SkincareQueries queries;
    private final Config config;
    private final PatientReader patients;
}
