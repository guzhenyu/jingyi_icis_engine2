package com.jingyicare.jingyi_icis_engine.service.search;

public record SearchField(String value, boolean pinyinEnabled) {
    public static SearchField literal(String value) {
        return new SearchField(value, false);
    }

    public static SearchField pinyin(String value) {
        return new SearchField(value, true);
    }
}
