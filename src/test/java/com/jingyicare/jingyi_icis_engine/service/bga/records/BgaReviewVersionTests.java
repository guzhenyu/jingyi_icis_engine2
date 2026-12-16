package com.jingyicare.jingyi_icis_engine.service.bga.records;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecordDetail;

class BgaReviewVersionTests {
    @Test
    void orderAndDeletedDetailsDoNotChangeVersionOrMutateCallerList() {
        PatientBgaRecord row = record();
        PatientBgaRecordDetail first = detail(1);
        PatientBgaRecordDetail last = detail(3);
        PatientBgaRecordDetail deleted = detail(2);
        deleted.setIsDeleted(true);
        List<PatientBgaRecordDetail> input = new ArrayList<>(List.of(last, deleted, first));
        String expected = BgaReviewVersion.of(row, List.of(first, last));
        assertThat(expected).matches("[0-9a-f]{64}");
        assertThat(BgaReviewVersion.of(row, input)).isEqualTo(expected);
        deleted.setParamValueStr("旧值");
        assertThat(BgaReviewVersion.of(row, input)).isEqualTo(expected);
        assertThat(input).containsExactly(last, deleted, first);
        assertThat(BgaReviewVersion.of(row, List.of(last, first))).isEqualTo(expected);
        assertThat(BgaReviewVersion.of(row, List.of(first))).isNotEqualTo(expected);
        deleted.setIsDeleted(false);
        assertThat(BgaReviewVersion.of(row, input)).isNotEqualTo(expected);
    }

    @Test
    void lengthAndNullMarkersDistinguishAdjacentTextAndEncodedZero() {
        PatientBgaRecord row = record();
        PatientBgaRecordDetail result = detail(1);
        List<PatientBgaRecordDetail> details = List.of(result);
        row.setRecordedBy("医生|甲");
        row.setRecordedByAccountName("乙");
        String original = BgaReviewVersion.of(row, details);
        row.setRecordedBy("医生");
        row.setRecordedByAccountName("甲|乙");
        assertThat(BgaReviewVersion.of(row, details)).isNotEqualTo(original);

        result.setParamValue("");
        result.setParamValueStr(null);
        String missingText = BgaReviewVersion.of(row, details);
        result.setParamValueStr("");
        String emptyText = BgaReviewVersion.of(row, details);
        result.setParamValue("!");
        String damaged = BgaReviewVersion.of(row, details);
        assertThat(List.of(missingText, emptyText, damaged)).doesNotHaveDuplicates();
    }

    @Test
    void sourceReviewAndSubMinuteChangesAreDetectedWithSameModificationTime() {
        PatientBgaRecord row = record();
        List<PatientBgaRecordDetail> details = List.of(detail(1));
        String baseline = BgaReviewVersion.of(row, details);
        row.setEffectiveTime(TIME.plusNanos(1_000));
        assertThat(BgaReviewVersion.of(row, details)).isNotEqualTo(baseline);
        row.setEffectiveTime(TIME);
        row.setRawRecordId(8L);
        assertThat(BgaReviewVersion.of(row, details)).isNotEqualTo(baseline);
        row.setRawRecordId(null);
        row.setLisItemCode("PANEL");
        assertThat(BgaReviewVersion.of(row, details)).isNotEqualTo(baseline);
        row.setLisItemCode(null);
        row.setFromMonitoring(true);
        assertThat(BgaReviewVersion.of(row, details)).isNotEqualTo(baseline);
        row.setFromMonitoring(false);
        row.setReviewedBy("reviewer");
        assertThat(BgaReviewVersion.of(row, details)).isNotEqualTo(baseline);
        row.setReviewedBy(null);
        assertThat(BgaReviewVersion.of(row, details)).isEqualTo(baseline);
        details.getFirst().setModifiedAt(TIME.plusNanos(1_000));
        assertThat(BgaReviewVersion.of(row, details)).isNotEqualTo(baseline);
    }

    private PatientBgaRecord record() {
        return PatientBgaRecord.builder()
            .id(9_007_199_254_740_993L).pid(12L).deptId("ICU").bgaCategoryId(1)
            .effectiveTime(TIME).modifiedAt(TIME).isDeleted(false).build();
    }

    private PatientBgaRecordDetail detail(long id) {
        return PatientBgaRecordDetail.builder()
            .id(id).recordId(9_007_199_254_740_993L).monitoringParamCode("param-" + id)
            .paramValue("").paramValueStr("0.00").modifiedAt(TIME).isDeleted(false).build();
    }

    private static final LocalDateTime TIME = LocalDateTime.of(2026, 12, 16, 8, 30, 5, 123_456_000);
}
