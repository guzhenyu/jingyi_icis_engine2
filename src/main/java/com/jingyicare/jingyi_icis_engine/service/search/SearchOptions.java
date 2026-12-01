package com.jingyicare.jingyi_icis_engine.service.search;

public record SearchOptions(boolean allowNonContiguousSubsequence) {
    public static SearchOptions standard() {
        return STANDARD;
    }

    private static final SearchOptions STANDARD = new SearchOptions(false);
}
