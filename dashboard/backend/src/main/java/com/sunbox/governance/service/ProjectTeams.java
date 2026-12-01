package com.sunbox.governance.service;

import com.sunbox.governance.api.ProjectTeamController.Create;
import com.sunbox.governance.api.ProjectTeamController.Update;
import com.sunbox.governance.repository.Store;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProjectTeams {
    private final Store store;

    public ProjectTeams(Store store) {
        this.store = store;
    }

    @Transactional
    public Map<String, Object> list(String actor, String project) {
        String role = requireMember(actor, project);
        var teams = store.list("""
                SELECT * FROM project_team WHERE project_id = ? ORDER BY name,team_id
                """, project);
        teams.forEach(this::addMembers);
        return Map.of("items", teams, "allowed_actions",
                manager(role) ? List.of("create", "update") : List.of());
    }

    public void requireManager(String actor, String project) {
        if (!manager(requireMember(actor, project))) {
            throw new RuleViolation(403, "team_manager_required", "需要项目负责人或管理员权限");
        }
    }

    public Map<String, Object> create(String actor, String project, Create body) {
        lockProject(project);
        requireManager(actor, project);
        checkName(project, body.name().strip(), "");
        var team = store.one("""
                INSERT INTO project_team(team_id,project_id,name) VALUES (?,?,?) RETURNING *
                """, "TEAM-" + FeatureService.randomId(), project, body.name().strip());
        audit(project, actor, "team.created", (String) team.get("team_id"));
        return addMembers(team);
    }

    public Map<String, Object> update(String actor, String project, String teamId, Update body) {
        lockProject(project);
        requireManager(actor, project);
        var team = store.one("SELECT * FROM project_team WHERE project_id=? AND team_id=? FOR UPDATE", project, teamId);
        if (team == null) {
            throw new RuleViolation(404, "team_not_found", "未找到此项目的团队");
        }
        FeatureService.checkVersion(team, body);
        checkName(project, body.name().strip(), teamId);
        var members = body.memberIds().stream().distinct().sorted().toList();
        for (String member : members) {
            if (store.role(project, member) == null) {
                throw new RuleViolation(422, "invalid_team_member", "团队成员须为当前项目的有效成员", "member_ids");
            }
        }
        store.execute("DELETE FROM project_team_member WHERE project_id=? AND team_id=?", project, teamId);
        for (String member : members) {
            store.execute("INSERT INTO project_team_member(project_id,team_id,member_id) VALUES (?,?,?)",
                    project, teamId, member);
        }
        var updated = store.one("""
                UPDATE project_team SET name=?,version=version+1,updated_at=now()
                WHERE project_id=? AND team_id=? RETURNING *
                """, body.name().strip(), project, teamId);
        audit(project, actor, "team.updated", teamId);
        return addMembers(updated);
    }

    private Map<String, Object> addMembers(Map<String, Object> team) {
        team.put("members", store.list("""
                SELECT m.member_id,m.display_name,pm.role,(pm.active AND m.active) AS active
                FROM project_team_member tm JOIN project_member pm USING(project_id,member_id)
                JOIN member m ON m.member_id=tm.member_id
                WHERE tm.project_id=? AND tm.team_id=? ORDER BY m.display_name,m.member_id
                """, team.get("project_id"), team.get("team_id")));
        return team;
    }

    private String requireMember(String actor, String project) {
        String role = store.role(project, actor);
        if (role == null) {
            throw new RuleViolation(404, "project_not_found", "未找到可访问的项目");
        }
        return role;
    }

    private boolean manager(String role) {
        return Set.of("project_owner", "admin").contains(role);
    }

    private void lockProject(String project) {
        store.one("SELECT project_id FROM project WHERE project_id=? FOR UPDATE", project);
    }

    private void checkName(String project, String name, String current) {
        if (store.one("SELECT 1 FROM project_team WHERE project_id=? AND name=? AND team_id<>?",
                project, name, current) != null) {
            throw new RuleViolation(409, "team_name_conflict", "项目已存在同名团队", "name");
        }
    }

    private void audit(String project, String actor, String type, String team) {
        store.execute("""
                INSERT INTO collaboration_audit_event(project_id,actor_member_id,event_type) VALUES (?,?,?)
                """, project, actor, type + ":" + team);
    }
}
