package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

class MedicationSelectionTests {
    @Test
    void activeSelectionUsesCatalogCompanyAndRateWhileKeepingActualDosage() {
        when(reader.findById(CATALOG_ID)).thenReturn(Optional.of(catalogItem(false)));
        MedicationDosagePB requested = dosage().setCatalogId(CATALOG_ID)
            .setCompany(" " + COMPANY + " ").build();

        Pair<StatusCode, MedicationDosageGroupPB> result = selection.prepare(
            group(requested), null);

        assertThat(result.getFirst()).isEqualTo(StatusCode.OK);
        MedicationDosagePB expected = requested.toBuilder()
            .setCompany(COMPANY).setShouldCalculateRate(true).build();
        assertThat(result.getSecond()).isEqualTo(group(expected));
    }

    @Test
    void deletedSelectionIsRejectedForNewOrdersAndReplacement() {
        when(reader.findById(CATALOG_ID)).thenReturn(Optional.of(catalogItem(true)));
        MedicationDosageGroupPB deleted = group(dosage().setCatalogId(CATALOG_ID).build());
        MedicationDosageGroupPB previous = group(dosage().setCatalogId(CATALOG_ID + 1).build());

        Pair<StatusCode, MedicationDosageGroupPB> newOrCopied = selection.prepare(deleted, null);
        assertThat(newOrCopied.getFirst()).isEqualTo(StatusCode.MEDICATION_CATALOG_DELETED);
        assertThat(newOrCopied.getSecond()).isNull();

        Pair<StatusCode, MedicationDosageGroupPB> replacement =
            selection.prepare(deleted, previous);
        assertThat(replacement.getFirst()).isEqualTo(StatusCode.MEDICATION_CATALOG_DELETED);
        assertThat(replacement.getSecond()).isNull();
    }

    @Test
    void retainedDuplicateLinesKeepTheirRateAndCompanyWithoutReloadingCatalog() {
        MedicationDosagePB first = dosage().setCatalogId(CATALOG_ID).setCompany(COMPANY)
            .setShouldCalculateRate(true).build();
        MedicationDosagePB second = first.toBuilder().setShouldCalculateRate(false).build();
        MedicationDosageGroupPB previous = group(first, second);

        MedicationDosagePB editedFirst = first.toBuilder().setDose(6).setIntakeVolMl(8).build();
        MedicationDosagePB editedSecond = second.toBuilder().setDose(8).setIntakeVolMl(11).build();
        MedicationDosagePB requestFirst = editedFirst.toBuilder()
            .setCompany(" " + COMPANY).setShouldCalculateRate(false).build();
        MedicationDosagePB requestSecond = editedSecond.toBuilder()
            .setShouldCalculateRate(true).build();

        Pair<StatusCode, MedicationDosageGroupPB> result = selection.prepare(
            group(requestFirst, requestSecond), previous);

        assertThat(result.getFirst()).isEqualTo(StatusCode.OK);
        assertThat(result.getSecond()).isEqualTo(group(editedFirst, editedSecond));
        verifyNoInteractions(reader);

        when(reader.findById(CATALOG_ID)).thenReturn(Optional.of(catalogItem(true)));
        Pair<StatusCode, MedicationDosageGroupPB> withAddedCopy = selection.prepare(
            group(requestFirst, requestSecond, requestSecond), previous);
        assertThat(withAddedCopy.getFirst()).isEqualTo(StatusCode.MEDICATION_CATALOG_DELETED);
        assertThat(withAddedCopy.getSecond()).isNull();
        verify(reader).findById(CATALOG_ID);
    }

    @Test
    void copyingLegacySnapshotRejectsExactDeletedKeyAndPreservesUnmatchedSnapshot() {
        when(reader.existsDeleted(CODE, NAME, SPEC, null)).thenReturn(true);
        MedicationDosagePB legacy = dosage().setShouldCalculateRate(true).build();

        Pair<StatusCode, MedicationDosageGroupPB> blocked = selection.prepare(group(legacy), null);
        assertThat(blocked.getFirst()).isEqualTo(StatusCode.MEDICATION_CATALOG_DELETED);
        assertThat(blocked.getSecond()).isNull();

        MedicationDosagePB otherSpec = legacy.toBuilder().setSpec("历史规格").build();
        MedicationDosageGroupPB unmatched = group(otherSpec);
        Pair<StatusCode, MedicationDosageGroupPB> result = selection.prepare(unmatched, null);
        assertThat(result.getFirst()).isEqualTo(StatusCode.OK);
        assertThat(result.getSecond()).isEqualTo(unmatched);
    }

    private static MedicationCatalog catalogItem(boolean deleted) {
        MedicationCatalog item = new MedicationCatalog();
        item.setId(CATALOG_ID);
        item.setCode(CODE);
        item.setName(NAME);
        item.setSpec(SPEC);
        item.setCompany(COMPANY);
        item.setDose(100);
        item.setDoseUnit("袋");
        item.setShouldCalculateRate(true);
        item.setDeleted(deleted);
        return item;
    }

    private static MedicationDosagePB.Builder dosage() {
        return MedicationDosagePB.newBuilder()
            .setCode(CODE).setName(NAME).setSpec(SPEC)
            .setDose(9.5).setDoseUnit("ml").setIntakeVolMl(12.25);
    }

    private static MedicationDosageGroupPB group(MedicationDosagePB... items) {
        return MedicationDosageGroupPB.newBuilder()
            .setDisplayName(NAME).addAllMd(List.of(items)).build();
    }

    private static final long CATALOG_ID = 42;
    private static final String CODE = "saline";
    private static final String NAME = "氯化钠注射液";
    private static final String SPEC = "100ml";
    private static final String COMPANY = "测试药厂";

    private final MedicationReader reader = mock(MedicationReader.class);
    private final MedicationSelection selection = new MedicationSelection(reader);
}
