package com.sunbox.governance.repository;

import java.util.Map;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class Store {
    private final JdbcTemplate jdbc;

    public Store(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> one(String sql, Object... args) {
        return jdbc.queryForList(sql, args).stream().findFirst().orElse(null);
    }

    public void execute(String sql, Object... args) {
        jdbc.update(sql, args);
    }

    public int update(String sql, Object... args) {
        return jdbc.update(sql, args);
    }

    public List<Map<String, Object>> list(String sql, Object... args) {
        return jdbc.queryForList(sql, args);
    }

    public String role(String projectId, String memberId) {
        var row = one("""
                SELECT pm.role FROM project_member pm JOIN member m USING (member_id)
                WHERE pm.project_id = ? AND pm.member_id = ? AND pm.active AND m.active
                FOR SHARE OF pm, m
                """, projectId, memberId);
        return row == null ? null : text(row, "role");
    }

    public static String text(Map<String, Object> row, String field) {
        return (String) row.get(field);
    }

    public static int number(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).intValue();
    }
}
