package com.jingyicare.jingyi_icis_engine.service.search;

public enum SearchMatchType {
    MATCH_ALL(0),
    ORIGINAL_EXACT(1),
    PINYIN_EXACT(2),
    INITIALS_EXACT(3),
    ORIGINAL_PARTIAL(4),
    PINYIN_PARTIAL(5),
    INITIALS_PARTIAL(6),
    LEGACY_SUBSEQUENCE(7),
    NONE(Integer.MAX_VALUE),
    INVALID_KEYWORD(Integer.MAX_VALUE);

    SearchMatchType(int priority) {
        this.priority = priority;
    }

    public int priority() {
        return priority;
    }

    private final int priority;
}
