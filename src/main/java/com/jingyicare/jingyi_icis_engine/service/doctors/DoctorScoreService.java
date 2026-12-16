package com.jingyicare.jingyi_icis_engine.service.doctors;

import static com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType.APACHE;
import static com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType.PADUA;
import static com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType.SOFA;

import java.util.function.Function;

import org.springframework.stereotype.Service;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.meta.DoctorScoreTypeService;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreWorkflow;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreWorkflow.Preview;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreWorkflow.RequestFailure;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

/** 旧路由与新版 Caprini 的 JSON 协议适配。独立于具体取数、评分及存储。 */
@Service
@RequiredArgsConstructor
public class DoctorScoreService {
    public GetDeptDoctorScoreTypesResp getDeptDoctorScoreTypes(String json) {
        return menus.getDeptDoctorScoreTypes(json);
    }

    public GenericResp addDeptDoctorScoreTypes(String json) {
        return menus.addDeptDoctorScoreTypes(json);
    }

    public GenericResp deleteDeptDoctorScoreType(String json) {
        return menus.deleteDeptDoctorScoreType(json);
    }

    public GenericResp reorderDeptDoctorScoreTypes(String json) {
        return menus.reorderDeptDoctorScoreTypes(json);
    }

    private interface Action<T> {
        T run() throws InvalidProtocolBufferException;
    }

    private <T> T request(Action<T> action, Function<ReturnCode, T> failure) {
        try {
            return action.run();
        } catch (InvalidProtocolBufferException e) {
            return failure.apply(config.getReturnCode(StatusCode.PARSE_JSON_FAILED));
        } catch (RequestFailure e) {
            return failure.apply(config.getReturnCode(e.code()));
        } catch (IllegalArgumentException e) {
            ReturnCode error = config.getReturnCode(StatusCode.INVALID_PARAM_VALUE);
            if (e.getMessage() != null) error = error.toBuilder().setMsg(e.getMessage()).build();
            return failure.apply(error);
        }
    }

    private DoctorScorePB meta() {
        return config.getConfig().getDoctorScore();
    }

    private ReturnCode ok() {
        return config.getReturnCode(StatusCode.OK);
    }

    public GetApacheScoresResp getApacheScores(String json) {
        return request(() -> {
            GetApacheScoresReq.Builder in = GetApacheScoresReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            DoctorScoreEntry data = workflow.list(APACHE, in.getPid(),
                in.getQueryStartIso8601(), in.getQueryEndIso8601(), in.getLimit());
            return GetApacheScoresResp.newBuilder().setRt(ok())
                .addAllRecord(data.getApacheIiList())
                .setScoreMeta(meta().getApacheIiMeta()).build();
        }, rt -> GetApacheScoresResp.newBuilder().setRt(rt).build());
    }

    public GetApacheScoreFactorsResp getApacheScoreFactors(String json) {
        return request(() -> {
            GetApacheScoreFactorsReq.Builder in = GetApacheScoreFactorsReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Preview p = workflow.preview(APACHE, in.getPid(), in.getEvalStartIso8601(),
                in.getEvalEndIso8601(), in.getScoredAtIso8601(), in.getScore(),
                in.getSkipCodeList(), in.getCalculateOnly());
            return GetApacheScoreFactorsResp.newBuilder().setRt(ok())
                .setScore((ApacheIIScorePB) p.score()).setAssessment(p.status())
                .addAllEvidence(p.evidence()).setEvalStartIso8601(p.start())
                .setEvalEndIso8601(p.end()).build();
        }, rt -> GetApacheScoreFactorsResp.newBuilder().setRt(rt).build());
    }

    public AddApacheScoreResp addApacheScore(String json) {
        return request(() -> {
            AddApacheScoreReq.Builder in = AddApacheScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Pair<ReturnCode, Long> saved = workflow.save(APACHE, in.getPid(), null,
                in.getScoredAtIso8601(), in.getEvalStartAtIso8601(), in.getEvalEndAtIso8601(),
                in.getScore(), in.getConfirmedMissingCodeList(), "");
            AddApacheScoreResp.Builder result = AddApacheScoreResp.newBuilder();
            if (saved.getSecond() != null) result.setId(saved.getSecond());
            return result.setRt(saved.getFirst()).build();
        }, rt -> AddApacheScoreResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updateApacheScore(String json) {
        return request(() -> {
            UpdateApacheScoreReq.Builder in = UpdateApacheScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Pair<ReturnCode, Long> saved = workflow.save(APACHE, null, in.getId(),
                in.getScoredAtIso8601(), in.getEvalStartAtIso8601(), in.getEvalEndAtIso8601(),
                in.getScore(), in.getConfirmedMissingCodeList(), in.getExpectedVersion());
            return ReturnCodeUtils.genericResponse(saved.getFirst());
        }, ReturnCodeUtils::genericResponse);
    }

    public GenericResp deleteApacheScore(String json) {
        return request(() -> {
            DeleteApacheScoreReq.Builder in = DeleteApacheScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            return ReturnCodeUtils.genericResponse(
                workflow.delete(APACHE, in.getId(), in.getExpectedVersion()));
        }, ReturnCodeUtils::genericResponse);
    }

    public GetApacheFactorDetailsResp getApacheFactorDetails(String json) {
        return request(() -> {
            GetApacheFactorDetailsReq.Builder in = GetApacheFactorDetailsReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            DiseaseItemDetailsPB details = workflow.details(APACHE, in.getPid(),
                in.getFactorCode(), in.getEvalStartIso8601(), in.getEvalEndIso8601());
            GetApacheFactorDetailsResp.Builder result = GetApacheFactorDetailsResp.newBuilder();
            if (details != null) result.setFactorDetails(details);
            return result.setRt(ok()).build();
        }, rt -> GetApacheFactorDetailsResp.newBuilder().setRt(rt).build());
    }

    public GetSofaScoresResp getSofaScores(String json) {
        return request(() -> {
            GetSofaScoresReq.Builder in = GetSofaScoresReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            DoctorScoreEntry data = workflow.list(SOFA, in.getPid(),
                in.getQueryStartIso8601(), in.getQueryEndIso8601(), in.getLimit());
            return GetSofaScoresResp.newBuilder().setRt(ok())
                .addAllRecord(data.getSofaList())
                .setScoreMeta(meta().getSofaMeta()).build();
        }, rt -> GetSofaScoresResp.newBuilder().setRt(rt).build());
    }

    public GetSofaScoreFactorsResp getSofaScoreFactors(String json) {
        return request(() -> {
            GetSofaScoreFactorsReq.Builder in = GetSofaScoreFactorsReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Preview p = workflow.preview(SOFA, in.getPid(), in.getEvalStartIso8601(),
                in.getEvalEndIso8601(), in.getScoredAtIso8601(), in.getScore(),
                in.getSkipCodeList(), in.getCalculateOnly());
            return GetSofaScoreFactorsResp.newBuilder().setRt(ok())
                .setScore((SOFAScorePB) p.score()).setAssessment(p.status())
                .addAllEvidence(p.evidence()).setEvalStartIso8601(p.start())
                .setEvalEndIso8601(p.end()).build();
        }, rt -> GetSofaScoreFactorsResp.newBuilder().setRt(rt).build());
    }

    public AddSofaScoreResp addSofaScore(String json) {
        return request(() -> {
            AddSofaScoreReq.Builder in = AddSofaScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Pair<ReturnCode, Long> saved = workflow.save(SOFA, in.getPid(), null,
                in.getScoredAtIso8601(), in.getEvalStartAtIso8601(), in.getEvalEndAtIso8601(),
                in.getScore(), in.getConfirmedMissingCodeList(), "");
            AddSofaScoreResp.Builder result = AddSofaScoreResp.newBuilder();
            if (saved.getSecond() != null) result.setId(saved.getSecond());
            return result.setRt(saved.getFirst()).build();
        }, rt -> AddSofaScoreResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updateSofaScore(String json) {
        return request(() -> {
            UpdateSofaScoreReq.Builder in = UpdateSofaScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Pair<ReturnCode, Long> saved = workflow.save(SOFA, null, in.getId(),
                in.getScoredAtIso8601(), in.getEvalStartAtIso8601(), in.getEvalEndAtIso8601(),
                in.getScore(), in.getConfirmedMissingCodeList(), in.getExpectedVersion());
            return ReturnCodeUtils.genericResponse(saved.getFirst());
        }, ReturnCodeUtils::genericResponse);
    }

    public GenericResp deleteSofaScore(String json) {
        return request(() -> {
            DeleteSofaScoreReq.Builder in = DeleteSofaScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            return ReturnCodeUtils.genericResponse(
                workflow.delete(SOFA, in.getId(), in.getExpectedVersion()));
        }, ReturnCodeUtils::genericResponse);
    }

    public GetSofaFactorDetailsResp getSofaFactorDetails(String json) {
        return request(() -> {
            GetSofaFactorDetailsReq.Builder in = GetSofaFactorDetailsReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            DiseaseItemDetailsPB details = workflow.details(SOFA, in.getPid(),
                in.getFactorCode(), in.getEvalStartIso8601(), in.getEvalEndIso8601());
            GetSofaFactorDetailsResp.Builder result = GetSofaFactorDetailsResp.newBuilder();
            if (details != null) result.setFactorDetails(details);
            return result.setRt(ok()).build();
        }, rt -> GetSofaFactorDetailsResp.newBuilder().setRt(rt).build());
    }

    // 两版共用请求和响应消息，路由决定类型。客户端不能通过正文更换版本。
    public GetVteCapriniScoresResp getVteCapriniScores(String json) {
        return getVteCapriniScores(json, DoctorScoreType.CAPRINI);
    }

    public GetVteCapriniScoresResp getVteCaprini2013Scores(String json) {
        return getVteCapriniScores(json, DoctorScoreType.CAPRINI_2013);
    }

    private GetVteCapriniScoresResp getVteCapriniScores(String json, DoctorScoreType type) {
        return request(() -> {
            GetVteCapriniScoresReq.Builder in = GetVteCapriniScoresReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            DoctorScoreEntry data = workflow.list(type, in.getPid(),
                in.getQueryStartIso8601(), in.getQueryEndIso8601(), in.getLimit());
            boolean current = type == DoctorScoreType.CAPRINI_2013;
            return GetVteCapriniScoresResp.newBuilder().setRt(ok())
                .addAllRecord(current ? data.getVteCaprini2013List() : data.getVteCapriniList())
                .setScoreMeta(current ? meta().getVteCaprini2013Meta()
                    : meta().getVteCapriniMeta()).build();
        }, rt -> GetVteCapriniScoresResp.newBuilder().setRt(rt).build());
    }

    public GetVteCapriniScoreFactorsResp getVteCapriniScoreFactors(String json) {
        return getVteCapriniScoreFactors(json, DoctorScoreType.CAPRINI);
    }

    public GetVteCapriniScoreFactorsResp getVteCaprini2013ScoreFactors(String json) {
        return getVteCapriniScoreFactors(json, DoctorScoreType.CAPRINI_2013);
    }

    private GetVteCapriniScoreFactorsResp getVteCapriniScoreFactors(
        String json, DoctorScoreType type
    ) {
        return request(() -> {
            GetVteCapriniScoreFactorsReq.Builder in = GetVteCapriniScoreFactorsReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Preview p = workflow.preview(type, in.getPid(), in.getEvalStartIso8601(),
                in.getEvalEndIso8601(), in.getScoredAtIso8601(), in.getScore(),
                in.getSkipCodeList(), in.getCalculateOnly());
            return GetVteCapriniScoreFactorsResp.newBuilder().setRt(ok())
                .setScore((VTECapriniScorePB) p.score()).setAssessment(p.status())
                .addAllEvidence(p.evidence()).setEvalStartIso8601(p.start())
                .setEvalEndIso8601(p.end()).build();
        }, rt -> GetVteCapriniScoreFactorsResp.newBuilder().setRt(rt).build());
    }

    public AddVteCapriniScoreResp addVteCapriniScore(String json) {
        return addVteCapriniScore(json, DoctorScoreType.CAPRINI);
    }

    public AddVteCapriniScoreResp addVteCaprini2013Score(String json) {
        return addVteCapriniScore(json, DoctorScoreType.CAPRINI_2013);
    }

    private AddVteCapriniScoreResp addVteCapriniScore(String json, DoctorScoreType type) {
        return request(() -> {
            AddVteCapriniScoreReq.Builder in = AddVteCapriniScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Pair<ReturnCode, Long> saved = workflow.save(type, in.getPid(), null,
                in.getScoredAtIso8601(), in.getEvalStartAtIso8601(), in.getEvalEndAtIso8601(),
                in.getScore(), in.getConfirmedMissingCodeList(), "");
            AddVteCapriniScoreResp.Builder result = AddVteCapriniScoreResp.newBuilder();
            if (saved.getSecond() != null) result.setId(saved.getSecond());
            return result.setRt(saved.getFirst()).build();
        }, rt -> AddVteCapriniScoreResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updateVteCapriniScore(String json) {
        return updateVteCapriniScore(json, DoctorScoreType.CAPRINI);
    }

    public GenericResp updateVteCaprini2013Score(String json) {
        return updateVteCapriniScore(json, DoctorScoreType.CAPRINI_2013);
    }

    private GenericResp updateVteCapriniScore(String json, DoctorScoreType type) {
        return request(() -> {
            UpdateVteCapriniScoreReq.Builder in = UpdateVteCapriniScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Pair<ReturnCode, Long> saved = workflow.save(type, null, in.getId(),
                in.getScoredAtIso8601(), in.getEvalStartAtIso8601(), in.getEvalEndAtIso8601(),
                in.getScore(), in.getConfirmedMissingCodeList(), in.getExpectedVersion());
            return ReturnCodeUtils.genericResponse(saved.getFirst());
        }, ReturnCodeUtils::genericResponse);
    }

    public GenericResp deleteVteCapriniScore(String json) {
        return deleteVteCapriniScore(json, DoctorScoreType.CAPRINI);
    }

    public GenericResp deleteVteCaprini2013Score(String json) {
        return deleteVteCapriniScore(json, DoctorScoreType.CAPRINI_2013);
    }

    private GenericResp deleteVteCapriniScore(String json, DoctorScoreType type) {
        return request(() -> {
            DeleteVteCapriniScoreReq.Builder in = DeleteVteCapriniScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            return ReturnCodeUtils.genericResponse(
                workflow.delete(type, in.getId(), in.getExpectedVersion()));
        }, ReturnCodeUtils::genericResponse);
    }

    public GetVtePaduaScoresResp getVtePaduaScores(String json) {
        return request(() -> {
            GetVtePaduaScoresReq.Builder in = GetVtePaduaScoresReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            DoctorScoreEntry data = workflow.list(PADUA, in.getPid(),
                in.getQueryStartIso8601(), in.getQueryEndIso8601(), in.getLimit());
            return GetVtePaduaScoresResp.newBuilder().setRt(ok())
                .addAllRecord(data.getVtePaduaList())
                .setScoreMeta(meta().getVtePaduaMeta()).build();
        }, rt -> GetVtePaduaScoresResp.newBuilder().setRt(rt).build());
    }

    public GetVtePaduaScoreFactorsResp getVtePaduaScoreFactors(String json) {
        return request(() -> {
            GetVtePaduaScoreFactorsReq.Builder in = GetVtePaduaScoreFactorsReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Preview p = workflow.preview(PADUA, in.getPid(), in.getEvalStartIso8601(),
                in.getEvalEndIso8601(), in.getScoredAtIso8601(), in.getScore(),
                in.getSkipCodeList(), in.getCalculateOnly());
            return GetVtePaduaScoreFactorsResp.newBuilder().setRt(ok())
                .setScore((VTEPaduaScorePB) p.score()).setAssessment(p.status())
                .addAllEvidence(p.evidence()).setEvalStartIso8601(p.start())
                .setEvalEndIso8601(p.end()).build();
        }, rt -> GetVtePaduaScoreFactorsResp.newBuilder().setRt(rt).build());
    }

    public AddVtePaduaScoreResp addVtePaduaScore(String json) {
        return request(() -> {
            AddVtePaduaScoreReq.Builder in = AddVtePaduaScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Pair<ReturnCode, Long> saved = workflow.save(PADUA, in.getPid(), null,
                in.getScoredAtIso8601(), in.getEvalStartAtIso8601(), in.getEvalEndAtIso8601(),
                in.getScore(), in.getConfirmedMissingCodeList(), "");
            AddVtePaduaScoreResp.Builder result = AddVtePaduaScoreResp.newBuilder();
            if (saved.getSecond() != null) result.setId(saved.getSecond());
            return result.setRt(saved.getFirst()).build();
        }, rt -> AddVtePaduaScoreResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updateVtePaduaScore(String json) {
        return request(() -> {
            UpdateVtePaduaScoreReq.Builder in = UpdateVtePaduaScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            Pair<ReturnCode, Long> saved = workflow.save(PADUA, null, in.getId(),
                in.getScoredAtIso8601(), in.getEvalStartAtIso8601(), in.getEvalEndAtIso8601(),
                in.getScore(), in.getConfirmedMissingCodeList(), in.getExpectedVersion());
            return ReturnCodeUtils.genericResponse(saved.getFirst());
        }, ReturnCodeUtils::genericResponse);
    }

    public GenericResp deleteVtePaduaScore(String json) {
        return request(() -> {
            DeleteVtePaduaScoreReq.Builder in = DeleteVtePaduaScoreReq.newBuilder();
            JsonFormat.parser().merge(json, in);
            return ReturnCodeUtils.genericResponse(
                workflow.delete(PADUA, in.getId(), in.getExpectedVersion()));
        }, ReturnCodeUtils::genericResponse);
    }

    private final ConfigProtoService config;
    private final DoctorScoreTypeService menus;
    private final DoctorScoreWorkflow workflow;
}
