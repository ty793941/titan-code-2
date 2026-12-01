package com.sunbox.governance.api;

import com.sunbox.governance.service.ProjectTeams;
import com.sunbox.governance.service.Writes;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects/{projectId}/teams")
public class ProjectTeamController {
    private final ProjectTeams teams;
    private final Writes writes;

    public ProjectTeamController(ProjectTeams teams, Writes writes) {
        this.teams = teams;
        this.writes = writes;
    }

    public record Create(@NotBlank @Size(max = 120) String name) {}

    public record Update(@NotNull @Positive Integer version, @NotBlank @Size(max = 120) String name,
            @NotNull @Size(max = 100) List<@NotBlank @Size(max = 64) String> memberIds) implements Requests.Versioned {}

    @GetMapping
    Map<String, Object> find(@PathVariable String projectId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return teams.list(writes.requireActor(auth), projectId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(@PathVariable String projectId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Create body) {
        return writes.apply(auth, key, "team.create:" + projectId, body,
                actor -> teams.create(actor, projectId, body), actor -> teams.requireManager(actor, projectId));
    }

    @PostMapping("/{teamId}")
    Map<String, Object> update(@PathVariable String projectId, @PathVariable String teamId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Update body) {
        return writes.apply(auth, key, "team.update:" + projectId + ":" + teamId, body,
                actor -> teams.update(actor, projectId, teamId, body), actor -> teams.requireManager(actor, projectId));
    }
}
