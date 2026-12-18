package com.jingyicare.jingyi_icis_engine.service.tubes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeRecord;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubePB;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader.DrainageParam;

class PatientDrainageReaderTests {
    @Test
    void snapshotDeduplicatesSegmentsAndPreservesRootNameAtRemovalBoundary() {
        when(typeRepository.findByIdInAndIsDeletedFalse(anyList()))
            .thenReturn(List.of(type(DRAINAGE_TYPE_ID, DRAINAGE_TYPE)));
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().setPid(PATIENT_ID)
            .addTubeRecords(PatientTubeDayEntryPB.newBuilder()
                .setRootTubeRecordId(10).setRootTubeName("Alpha")
                .setRecord(PatientTubeRecordPB.newBuilder()
                    .setPatientTubeRecordId(11).setTubeTypeId(DRAINAGE_TYPE_ID)
                    .setTubeName("Beta").setInsertedAtIso8601("2026-12-09T23:00Z")
                    .setRemovedAtIso8601("2026-12-10T00:00Z"))).build();
        assertThat(reader.listSegments(List.of(day, day), START_UTC, END_UTC)).hasSize(1);
        assertThat(reader.listParams(List.of(day, day), START_UTC, END_UTC))
            .containsExactly(new DrainageParam("tube_ylg_Alpha", "Alpha"));
        assertThat(reader.listParamCodes(List.of(day), START_UTC.plusSeconds(1), END_UTC))
            .isEmpty();
        verifyNoInteractions(recordRepository);
    }

    @Test
    void listParamsUsesRootNameAndReturnsUniqueParamsSortedByCode() {
        PatientTubeRecord root = record(10L, 10L, DRAINAGE_TYPE_ID, "Zeta");
        PatientTubeRecord replacement = record(11L, 10L, DRAINAGE_TYPE_ID, "Replacement");
        PatientTubeRecord sameName = record(12L, 12L, DRAINAGE_TYPE_ID, "Zeta");
        PatientTubeRecord otherTube = record(13L, 13L, DRAINAGE_TYPE_ID, "Alpha");
        when(recordRepository.findByPidAndDateRange(PATIENT_ID, START_UTC, END_UTC))
            .thenReturn(List.of(replacement, sameName, otherTube));
        when(recordRepository.findByIdInAndIsDeletedFalse(List.of(10L)))
            .thenReturn(List.of(root));
        when(typeRepository.findByIdInAndIsDeletedFalse(anyList()))
            .thenReturn(List.of(type(DRAINAGE_TYPE_ID, DRAINAGE_TYPE)));

        assertThat(reader.listParams(PATIENT_ID, START_UTC, END_UTC)).containsExactly(
            new DrainageParam("tube_ylg_Alpha", "Alpha"),
            new DrainageParam("tube_ylg_Zeta", "Zeta"));
        verify(recordRepository).findByPidAndDateRange(PATIENT_ID, START_UTC, END_UTC);
        verify(recordRepository).findByIdInAndIsDeletedFalse(List.of(10L));
    }

    @Test
    void listParamsUsesSegmentNameWhenRootIsUnavailableAndExcludesOtherTypes() {
        PatientTubeRecord missingRoot = record(11L, 10L, DRAINAGE_TYPE_ID, "Local");
        PatientTubeRecord otherType = record(12L, 12L, 2, "Access");
        PatientTubeRecord missingType = record(13L, 13L, 3, "Missing");
        when(recordRepository.findByPidAndDateRange(PATIENT_ID, START_UTC, END_UTC))
            .thenReturn(List.of(missingRoot, otherType, missingType));
        when(recordRepository.findByIdInAndIsDeletedFalse(List.of(10L))).thenReturn(List.of());
        when(typeRepository.findByIdInAndIsDeletedFalse(anyList()))
            .thenReturn(List.of(type(DRAINAGE_TYPE_ID, DRAINAGE_TYPE), type(2, "其他管道")));

        assertThat(reader.listParams(PATIENT_ID, START_UTC, END_UTC))
            .containsExactly(new DrainageParam("tube_ylg_Local", "Local"));
    }

    @Test
    void legacyTubeWithoutRootRetainsItsNameAndRemovalBoundary() {
        PatientTubeRecord tube = record(10L, 10L, DRAINAGE_TYPE_ID, "Alpha");
        tube.setRootTubeRecordId(null);
        tube.setInsertedAt(START_UTC.minusHours(1));
        tube.setRemovedAt(START_UTC);
        when(recordRepository.findByPidAndDateRange(PATIENT_ID, START_UTC, END_UTC))
            .thenReturn(List.of(tube));
        when(typeRepository.findByIdInAndIsDeletedFalse(anyList()))
            .thenReturn(List.of(type(DRAINAGE_TYPE_ID, DRAINAGE_TYPE)));

        assertThat(reader.listSegments(PATIENT_ID, START_UTC, END_UTC))
            .singleElement().satisfies(segment -> {
                assertThat(segment.paramCode()).isEqualTo("tube_ylg_Alpha");
                assertThat(segment.overlaps(START_UTC, END_UTC)).isTrue();
                assertThat(segment.overlaps(START_UTC.plusSeconds(1), END_UTC)).isFalse();
                assertThat(segment.overlaps(START_UTC.minusDays(1), tube.getInsertedAt()))
                    .isFalse();
            });
    }

    @Test
    void listParamCodesKeepsLegacyOpenBoundsAndReturnsOnlyCodes() {
        LocalDateTime earliest = LocalDateTime.of(1900, 1, 1, 0, 0);
        LocalDateTime latest = LocalDateTime.of(9999, 1, 1, 0, 0);
        PatientTubeRecord tube = record(10L, 10L, DRAINAGE_TYPE_ID, "Alpha");
        when(recordRepository.findByPidAndDateRange(PATIENT_ID, earliest, latest))
            .thenReturn(List.of(tube));
        when(typeRepository.findByIdInAndIsDeletedFalse(anyList()))
            .thenReturn(List.of(type(DRAINAGE_TYPE_ID, DRAINAGE_TYPE)));

        assertThat(reader.listParamCodes(PATIENT_ID, null, null)).containsExactly("tube_ylg_Alpha");
        verify(recordRepository).findByPidAndDateRange(PATIENT_ID, earliest, latest);
    }

    private static PatientTubeRecord record(long id, long rootId, int typeId, String name) {
        return PatientTubeRecord.builder()
            .id(id)
            .rootTubeRecordId(rootId)
            .tubeTypeId(typeId)
            .tubeName(name)
            .build();
    }

    private static TubeType type(int id, String category) {
        return TubeType.builder().id(id).type(category).build();
    }

    private static final long PATIENT_ID = 42L;
    private static final int DRAINAGE_TYPE_ID = 1;
    private static final String DRAINAGE_TYPE = "引流管";
    private static final LocalDateTime START_UTC = LocalDateTime.of(2026, 12, 10, 0, 0);
    private static final LocalDateTime END_UTC = START_UTC.plusDays(1);

    private final PatientTubeRecordRepository recordRepository =
        mock(PatientTubeRecordRepository.class);
    private final TubeTypeRepository typeRepository = mock(TubeTypeRepository.class);
    private final PatientDrainageReader reader = new PatientDrainageReader(
        Config.newBuilder().setTube(TubePB.newBuilder().setDrainageTubeType(DRAINAGE_TYPE)).build(),
        recordRepository, typeRepository);
}
