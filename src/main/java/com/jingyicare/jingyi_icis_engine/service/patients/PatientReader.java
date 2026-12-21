package com.jingyicare.jingyi_icis_engine.service.patients;

import static com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.patients.BedConfig;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientBedHistory;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.ReadmissionHistory;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.BedConfigPB;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientBedHistoryRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.ReadmissionHistoryRepository;
import com.jingyicare.jingyi_icis_engine.service.patients.bed.BedMapper;
import com.jingyicare.jingyi_icis_engine.service.patients.bed.BedMetaReader;
import com.jingyicare.jingyi_icis_engine.service.patients.bed.BedMetaReader.BedKey;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
@Slf4j
public class PatientReader {
    public PatientReader(
        PatientRecordRepository patientRepo,
        PatientBedHistoryRepository bedHistoryRepo,
        ReadmissionHistoryRepository readmissionRepo,
        BedMetaReader bedMetaReader
    ) {
        this.patientRepo = patientRepo;
        this.bedHistoryRepo = bedHistoryRepo;
        this.readmissionRepo = readmissionRepo;
        this.bedMetaReader = bedMetaReader;
    }

    public Optional<PatientRecord> findById(long patientId) {
        return patientRepo.findById(patientId);
    }

    public Map<Long, PatientRecord> findByIds(Collection<Long> patientIds) {
        if (patientIds.isEmpty()) return Map.of();
        return patientRepo.findByIdIn(patientIds.stream().distinct().toList()).stream()
            .collect(Collectors.toMap(PatientRecord::getId, Function.identity()));
    }

    // 转出和医生评分均可能落在统计起点，保留恰在起点出科的记录。
    public List<PatientRecord> findQcPatients(
        List<String> deptIds, LocalDateTime start, LocalDateTime end
    ) {
        if (deptIds.isEmpty()) return List.of();
        return patientRepo.findQcPatients(deptIds, start, end,
            ADMISSION_STATUS_ADMITTED, ADMISSION_STATUS_DISCHARGED);
    }

    @Transactional
    public PatientRecord getPatientRecordInIcu(Long patientId) {
        Optional<PatientRecord> optPatient = patientRepo.findById(patientId);
        if (optPatient.isEmpty()) {
            log.error("Patient record not found for patientId: {}", patientId);
            return null;
        }

        PatientRecord patient = optPatient.get();
        if (patient.getAdmissionStatus() != ADMISSION_STATUS_ADMITTED) {
            log.error("Patient is not in ICU for patientId: {}", patientId);
            return null;
        }

        if (patient.getAdmissionTime() == null) {
            log.error("Admission time not found for patientId: {}", patientId);
            return null;
        }

        if (StrUtils.isBlank(patient.getDeptId())) {
            log.error("Dept id not found for patientId: {}", patientId);
            return null;
        }

        return patient;
    }

    @Transactional
    public List<PatientRecord> getAllPatientsInIcu(String deptId) {
        List<PatientRecord> patients = patientRepo.findByDeptIdAndAdmissionStatus(
            deptId, ADMISSION_STATUS_ADMITTED);
        if (patients.isEmpty()) {
            log.warn("No patients found in ICU");
        }
        return patients;
    }

    public StatusCode validateTime(PatientRecord patientRecord, LocalDateTime timepoint) {
        return validateTime(patientRecord, timepoint, timepoint);
    }

    public StatusCode validateAdmissionTime(PatientRecord patientRecord, LocalDateTime checkTime) {
        if (checkTime == null) {
            log.error("Timepoint is null");
            return StatusCode.INVALID_SHIFT_TIME;
        }
        LocalDateTime admissionTime = patientRecord.getAdmissionTime();
        if (admissionTime == null || checkTime.isBefore(admissionTime)) {
            log.error("Timepoint is before admission time: {} - {}", checkTime, admissionTime);
            return StatusCode.EFFECTIVE_TIME_BEFORE_ADMISSION;
        }
        return StatusCode.OK;
    }

    // 时段记录可单独指定入科校验时间，出科仍按原记录时间判断。
    public StatusCode validateTime(
        PatientRecord patientRecord, LocalDateTime timepoint, LocalDateTime admissionCheckTime
    ) {
        if (timepoint == null) {
            log.error("Timepoint is null");
            return StatusCode.INVALID_SHIFT_TIME;
        }
        StatusCode status = validateAdmissionTime(patientRecord, admissionCheckTime);
        if (status != StatusCode.OK) return status;
        LocalDateTime dischargeTime = patientRecord.getDischargeTime();
        if (dischargeTime != null && timepoint.isAfter(dischargeTime)) {
            log.error("Timepoint is after discharge time: {} - {}", timepoint, dischargeTime);
            return StatusCode.EFFECTIVE_TIME_AFTER_DISCHARGE;
        }
        return StatusCode.OK;
    }

    public Optional<BedConfig> findBed(PatientRecord patient) {
        return bedMetaReader.findActiveBedByHisNumber(
            patient.getDeptId(), patient.getHisBedNumber());
    }

    public BedConfigPB findBedConfigByHisBedNumber(String deptId, String hisBedNumber) {
        BedConfig bedConfig = bedMetaReader.findActiveBedByHisNumber(deptId, hisBedNumber)
            .orElse(null);
        if (bedConfig == null) return null;

        Map<String, List<PatientRecord>> patientMap = patientRepo
            .findByDeptIdAndAdmissionStatusIn(
                deptId, List.of(ADMISSION_STATUS_PRE_ADMISSION, ADMISSION_STATUS_ADMITTED))
            .stream()
            .collect(Collectors.groupingBy(PatientRecord::getHisBedNumber));
        List<PatientRecord> patients = patientMap.get(hisBedNumber);
        if (patients == null || patients.isEmpty()) return BedMapper.toBedConfigPB(bedConfig, null);
        if (patients.size() > 1) {
            log.error("HIS 床号 {} 对应多个患者，使用第一个患者", hisBedNumber);
        }
        return BedMapper.toBedConfigPB(bedConfig, patients.getFirst());
    }

    public Map<String, BedConfig> getBedConfigMap(String deptId) {
        return bedMetaReader.findActiveBedsByDepartment(deptId)
            .stream()
            .collect(Collectors.toMap(BedConfig::getHisBedNumber, Function.identity()));
    }

    public Pair<StatusCode, Map<Long, String>> findDisplayBedNumbers(
        Collection<PatientRecord> patients
    ) {
        List<BedKey> beds = patients.stream()
            .map(patient -> new BedKey(patient.getDeptId(), patient.getHisBedNumber()))
            .distinct().toList();
        Pair<StatusCode, Map<BedKey, String>> result = bedMetaReader.findDisplayBedNumbers(beds);
        if (result.getFirst() != StatusCode.OK) {
            return new Pair<>(result.getFirst(), Map.of());
        }
        Map<Long, String> displayBedNumbers = new HashMap<>();
        for (PatientRecord patient : patients) {
            BedKey bed = new BedKey(patient.getDeptId(), patient.getHisBedNumber());
            displayBedNumbers.put(patient.getId(),
                result.getSecond().getOrDefault(bed, patient.getHisBedNumber()));
        }
        return new Pair<>(StatusCode.OK, displayBedNumbers);
    }

    public BedHistory findBedHistory(PatientRecord patient) {
        LocalDateTime startUtc = patient.getAdmissionTime();
        if (startUtc == null) {
            log.warn("患者 {} 缺少入科时间，无法构建床位时间线", patient.getId());
            return new BedHistory(List.of(), patient.getDischargeTime());
        }

        List<PatientBedHistory> changes = bedHistoryRepo
            .findByPatientIdAndSwitchTimeAfterOrderBySwitchTimeAscIdAsc(
                patient.getId(), startUtc);
        List<BedHistoryEntry> entries = new ArrayList<>();
        for (PatientBedHistory change : changes) {
            if (!change.getSwitchTime().isAfter(startUtc)) continue;
            // 类型属于本段结束事件；重返入科对应的前一段保留为出科间隔。
            entries.add(new BedHistoryEntry(
                change.getHisBedNumber(), change.getDeviceBedNumber(),
                change.getDisplayBedNumber(), startUtc, change.getSwitchType()));
            startUtc = change.getSwitchTime();
        }

        BedConfig currentBed = findBed(patient).orElse(null);
        // 最后一段依赖当前床位配置。缺少修改时间时保留住床事实，禁止按该配置补采。
        LocalDateTime samplingStart = currentBed == null ? null : currentBed.getModifiedAt();
        if (samplingStart != null && samplingStart.isBefore(startUtc)) samplingStart = startUtc;
        entries.add(new BedHistoryEntry(
            patient.getHisBedNumber(),
            currentBed == null ? "" : currentBed.getDeviceBedNumber(),
            currentBed == null ? "" : currentBed.getDisplayBedNumber(),
            startUtc, SWITCH_TYPE_NORMAL, samplingStart));
        return new BedHistory(List.copyOf(entries), patient.getDischargeTime());
    }

    public Map<Long, List<PatientBedHistory>> findBedChanges(Collection<Long> patientIds) {
        if (patientIds.isEmpty()) return Map.of();
        return bedHistoryRepo.findByPatientIdInOrderBySwitchTimeAscIdAsc(
                patientIds.stream().distinct().toList()).stream()
            .collect(Collectors.groupingBy(PatientBedHistory::getPatientId));
    }

    public Map<Long, List<ReadmissionHistory>> findReadmissions(Collection<Long> patientIds) {
        if (patientIds.isEmpty()) return Map.of();
        return readmissionRepo.findByPatientIdInOrderByIcuDischargeTimeAscIdAsc(
                patientIds.stream().distinct().toList()).stream()
            .collect(Collectors.groupingBy(ReadmissionHistory::getPatientId));
    }

    public record BedHistory(List<BedHistoryEntry> entries, LocalDateTime endUtc) {}

    public record BedHistoryEntry(
        String hisBedNumber,
        String deviceBedNumber,
        String displayBedNumber,
        LocalDateTime startUtc,
        Integer switchType,
        LocalDateTime samplingStartUtc
    ) {
        // 历史快照已保存当时的设备床号。换床记录的修改时间不代表住床起点。
        public BedHistoryEntry(
            String hisBedNumber, String deviceBedNumber, String displayBedNumber,
            LocalDateTime startUtc, Integer switchType
        ) {
            this(hisBedNumber, deviceBedNumber, displayBedNumber, startUtc, switchType, startUtc);
        }
    }

    private final PatientRecordRepository patientRepo;
    private final PatientBedHistoryRepository bedHistoryRepo;
    private final ReadmissionHistoryRepository readmissionRepo;
    private final BedMetaReader bedMetaReader;
}
