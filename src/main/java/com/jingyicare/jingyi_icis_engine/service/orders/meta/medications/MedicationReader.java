package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MedicationCatalogEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationCatalogRepository;
import com.jingyicare.jingyi_icis_engine.service.search.SearchField;
import com.jingyicare.jingyi_icis_engine.service.search.SearchMatch;
import com.jingyicare.jingyi_icis_engine.service.search.SearchOptions;
import com.jingyicare.jingyi_icis_engine.service.search.TextSearchService;

@Service
public class MedicationReader {
    public MedicationReader(
        MedicationCatalogRepository catalogRepo, TextSearchService textSearchService
    ) {
        this.catalogRepo = catalogRepo;
        this.textSearchService = textSearchService;
    }

    public List<MedicationCatalogEntryPB> searchMedications(String keyword, int limit) {
        SearchOptions options = SearchOptions.standard();
        return catalogRepo.findAllByDeletedFalse().stream()
            .map(entry -> new SearchResult(entry, textSearchService.match(
                keyword,
                List.of(SearchField.literal(entry.getCode()), SearchField.pinyin(entry.getName()),
                    SearchField.literal(entry.getSpec()), SearchField.literal(entry.getCompany())),
                options)))
            .filter(result -> result.match().matched())
            .sorted(Comparator.<SearchResult>comparingInt(
                    result -> result.match().type().priority())
                .thenComparingInt(result -> result.match().fieldIndex())
                .thenComparing(result -> result.entry().getCode())
                .thenComparing(result -> result.entry().getName())
                .thenComparing(result -> result.entry().getSpec())
                .thenComparing(result -> result.entry().getCompany(),
                    Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(result -> result.entry().getId()))
            .limit(limit == 0 ? Long.MAX_VALUE : limit)
            .map(result -> MedicationMapper.toMedicationCatalogEntryPB(result.entry()))
            .toList();
    }

    public Optional<MedicationCatalog> findById(long id) {
        return catalogRepo.findById(id);
    }

    public boolean existsDeleted(String code, String name, String spec, String company) {
        return catalogRepo.existsByCodeAndNameAndSpecAndCompanyAndDeletedTrue(
            code, name, spec, MedicationMapper.normalizeCompany(company));
    }

    private record SearchResult(MedicationCatalog entry, SearchMatch match) {}

    private final MedicationCatalogRepository catalogRepo;
    private final TextSearchService textSearchService;
}
