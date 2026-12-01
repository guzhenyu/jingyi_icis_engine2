package com.jingyicare.jingyi_icis_engine.service.search;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
public class TextSearchService {
    public SearchMatch match(String keyword, List<SearchField> fields, SearchOptions options) {
        String query = normalize(keyword);
        if (query.codePointCount(0, query.length()) > MAX_KEYWORD_CODE_POINTS) {
            return new SearchMatch(SearchMatchType.INVALID_KEYWORD, -1);
        }
        if (query.isEmpty()) return new SearchMatch(SearchMatchType.MATCH_ALL, -1);

        SearchMatch best = new SearchMatch(SearchMatchType.NONE, -1);
        for (int i = 0; i < fields.size(); i++) {
            SearchField field = fields.get(i);
            String value = normalize(field.value());
            if (value.isEmpty()) continue;

            best = better(best, classify(value, query, i, options,
                SearchMatchType.ORIGINAL_EXACT, SearchMatchType.ORIGINAL_PARTIAL));
            if (best.type() == SearchMatchType.ORIGINAL_EXACT) return best;
            if (field.pinyinEnabled()) {
                best = better(best, classify(normalize(StrUtils.toPinyin(value)), query, i, options,
                    SearchMatchType.PINYIN_EXACT, SearchMatchType.PINYIN_PARTIAL));
                best = better(best, classify(normalize(StrUtils.toPinyinInitials(value)),
                    query, i, options, SearchMatchType.INITIALS_EXACT,
                    SearchMatchType.INITIALS_PARTIAL));
            }
        }
        return best;
    }

    private SearchMatch classify(
        String value, String query, int fieldIndex, SearchOptions options,
        SearchMatchType exact, SearchMatchType partial
    ) {
        if (value.equals(query)) return new SearchMatch(exact, fieldIndex);
        if (value.contains(query)) return new SearchMatch(partial, fieldIndex);
        if (options.allowNonContiguousSubsequence() && isSubsequence(value, query)) {
            return new SearchMatch(SearchMatchType.LEGACY_SUBSEQUENCE, fieldIndex);
        }
        return new SearchMatch(SearchMatchType.NONE, -1);
    }

    private SearchMatch better(SearchMatch current, SearchMatch candidate) {
        return candidate.type().priority() < current.type().priority() ? candidate : current;
    }

    private boolean isSubsequence(String value, String query) {
        int queryOffset = 0;
        for (int valueOffset = 0; valueOffset < value.length();) {
            int codePoint = value.codePointAt(valueOffset);
            if (codePoint == query.codePointAt(queryOffset)) {
                queryOffset += Character.charCount(codePoint);
                if (queryOffset == query.length()) return true;
            }
            valueOffset += Character.charCount(codePoint);
        }
        return false;
    }

    private String normalize(String value) {
        return value == null ? ""
            : Normalizer.normalize(value, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }

    private static final int MAX_KEYWORD_CODE_POINTS = 128;
}
