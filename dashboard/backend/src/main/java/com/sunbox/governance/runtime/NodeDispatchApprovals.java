package com.sunbox.governance.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

final class NodeDispatchApprovals {
    private final Path directory;
    private final String repositoryId;
    private final String provider;
    private final String model;
    private final ObjectMapper json;

    NodeDispatchApprovals(Path directory, String repositoryId, String provider, String model, ObjectMapper json)
            throws IOException {
        this.directory = directory.toRealPath();
        this.repositoryId = repositoryId;
        this.provider = provider;
        this.model = model;
        this.json = json;
    }

    Optional<ObjectNode> resolve(JsonNode dispatch) throws IOException {
        String taskId = dispatch.path("task_id").asText();
        if (!taskId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("派发任务编号无效");
        }
        if (!repositoryId.equals(dispatch.path("repository_id").asText())
                || !Set.of("implementation", "bug_fix", "testing", "review").contains(dispatch.path("task_type").asText())) {
            return Optional.empty();
        }
        Path approvalFile = directory.resolve(taskId + ".json");
        Path promptFile = directory.resolve(taskId + ".txt");
        if (!Files.isRegularFile(approvalFile, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(promptFile, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        if (Files.size(approvalFile) > 16_384 || Files.size(promptFile) > 65_536) {
            throw new IllegalArgumentException("节点授权文件超过大小限制");
        }
        var approval = json.readTree(approvalFile.toFile());
        String commit = dispatch.path("base_commit").asText();
        if (!commit.matches("[0-9a-f]{40}|[0-9a-f]{64}") || !commit.equals(approval.path("base_commit").asText())
                || !dispatch.path("spec_revision_id").asText("").equals(approval.path("spec_revision_id").asText(""))) {
            throw new IllegalArgumentException("派发基准与节点授权记录不一致");
        }
        String worktree = approval.path("worktree_path").asText();
        String branch = approval.path("branch_name").asText();
        if (worktree.isBlank() || !Path.of(worktree).isAbsolute() || branch.isBlank()) {
            throw new IllegalArgumentException("节点授权工作区和分支无效");
        }
        String bugAction = approval.path("bug_action").asText("");
        String taskType = dispatch.path("task_type").asText();
        if ("review".equals(taskType) && !"HEAD".equals(branch)) {
            throw new IllegalArgumentException("审查任务需要分离头 Worktree");
        }
        if (!bugAction.isEmpty() && !switch (bugAction) {
            case "report", "retest" -> "testing".equals(taskType) && "HEAD".equals(branch);
            case "fix" -> "bug_fix".equals(taskType) && !"HEAD".equals(branch);
            default -> false;
        }) {
            throw new IllegalArgumentException("Bug 动作与派发任务或 Worktree 分支不匹配");
        }
        var task = json.createObjectNode().put("task_id", taskId)
                .put("task_type", taskType)
                .put("execution_id", dispatch.path("execution_id").asText())
                .put("task_version", dispatch.path("task_version").asInt())
                .put("base_commit", commit)
                .put("worktree_path", worktree).put("branch_name", branch)
                .put("prompt_file", promptFile.toString()).put("provider", provider).put("model", model);
        if (!bugAction.isEmpty()) {
            task.put("bug_action", bugAction);
        }
        var revision = dispatch.get("spec_revision_id");
        if (revision != null && !revision.isNull()) {
            task.set("spec_revision_id", revision);
        }
        return Optional.of(task);
    }
}
