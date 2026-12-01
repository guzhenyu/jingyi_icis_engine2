package com.jingyicare.jingyi_icis_engine.service.search;

public record SearchMatch(SearchMatchType type, int fieldIndex) {
    public boolean matched() {
        return type != SearchMatchType.NONE && type != SearchMatchType.INVALID_KEYWORD;
    }
}
