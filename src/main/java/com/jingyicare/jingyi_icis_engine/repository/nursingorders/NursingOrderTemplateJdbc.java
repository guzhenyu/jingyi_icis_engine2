package com.jingyicare.jingyi_icis_engine.repository.nursingorders;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;

public final class NursingOrderTemplateJdbc {
    private NursingOrderTemplateJdbc() {}

    public static String findGroupDeptId(JdbcTemplate jdbcTemplate, int groupId) {
        List<String> results = jdbcTemplate.queryForList(
            "SELECT dept_id FROM nursing_order_template_groups WHERE id = ?",
            String.class, groupId);
        return results.isEmpty() ? null : results.getFirst();
    }

    public static String findTemplateDeptId(JdbcTemplate jdbcTemplate, int templateId) {
        List<String> results = jdbcTemplate.queryForList(
            "SELECT dept_id FROM nursing_order_templates WHERE id = ?", String.class, templateId);
        return results.isEmpty() ? null : results.getFirst();
    }
}
