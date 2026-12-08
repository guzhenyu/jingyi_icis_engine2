package com.jingyicare.jingyi_icis_engine.service.debug;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@Service
public class PatientSnapshotDebugger {
    public PatientSnapshotDebugger(SnapshotService snapshotService) {
        this.snapshotService = snapshotService;
    }

    public String getSnapshotText(long pid, String date, int forceRefresh) {
        if (forceRefresh != 0 && forceRefresh != 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "forcerefresh 应为 0 或 1");
        }
        if (!date.matches("[0-9]{8}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "date 应为 yyyyMMdd");
        }
        LocalDate statisticsDate;
        try {
            statisticsDate = LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "date 不是有效的统计日期", e);
        }

        Pair<ReturnCode, List<PatientSnapshotPB>> result =
            snapshotService.get(pid, List.of(statisticsDate), forceRefresh == 1);
        ReturnCode code = result.getFirst();
        return switch (code.getCode()) {
            case StatusCode.OK_VALUE -> ProtoUtils.protoToTxt(result.getSecond().getFirst());
            case StatusCode.INVALID_PARAM_VALUE_VALUE ->
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, code.getMsg());
            case StatusCode.PATIENT_NOT_FOUND_VALUE ->
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, code.getMsg());
            default -> throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR);
        };
    }

    private final SnapshotService snapshotService;
}
