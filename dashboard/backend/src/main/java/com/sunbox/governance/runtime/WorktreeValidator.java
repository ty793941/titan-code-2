package com.sunbox.governance.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class WorktreeValidator {
    private static final String SHA = "[0-9a-f]{40}|[0-9a-f]{64}";

    public record Binding(Path repository, Path worktree, String branch, String baseCommit) {}

    public Path validate(Binding binding) throws IOException, InterruptedException {
        Path repository = binding.repository().toRealPath();
        Path worktree = binding.worktree().toRealPath();
        if (worktree.equals(repository) || !Files.isRegularFile(worktree.resolve(".git"))
                || !worktree.equals(Path.of(git(worktree, "rev-parse", "--show-toplevel")).toRealPath())
                || !commonDirectory(repository).equals(commonDirectory(worktree))) {
            throw new IllegalArgumentException("任务工作区必须是授权仓库的独立 Git Worktree");
        }
        String branch = git(worktree, "rev-parse", "--abbrev-ref", "HEAD");
        if (!branch.equals(binding.branch())) {
            throw new IllegalArgumentException("任务分支和当前 Git Worktree 不匹配");
        }
        if (binding.baseCommit() == null || !binding.baseCommit().matches(SHA)) {
            throw new IllegalArgumentException("基准必须使用完整 Git 提交哈希");
        }
        git(worktree, "merge-base", "--is-ancestor", binding.baseCommit(), "HEAD");
        if ("HEAD".equals(branch) && !binding.baseCommit().equals(head(worktree))) {
            throw new IllegalArgumentException("分离头指针工作区必须检出任务指定提交");
        }
        return worktree;
    }

    public String head(Path worktree) throws IOException, InterruptedException {
        return git(worktree, "rev-parse", "--verify", "HEAD");
    }

    public boolean clean(Path worktree) throws IOException, InterruptedException {
        return git(worktree, "status", "--porcelain", "--untracked-files=all").isEmpty();
    }

    public String publishFix(Binding binding, Path worktree, Path evidenceRepo, String executionId)
            throws IOException, InterruptedException {
        Path mirror = evidenceRepo.toRealPath();
        if (!"true".equals(git(mirror, "rev-parse", "--is-bare-repository"))) {
            throw new IllegalArgumentException("Bug 证据仓库必须是本地裸仓库");
        }
        if (!executionId.matches("[A-Za-z0-9_-]{1,64}") || !worktree.equals(validate(binding))
                || "HEAD".equals(binding.branch())) {
            throw new IllegalArgumentException("修复执行或工作区不符合节点授权");
        }
        String sha = head(worktree);
        if (binding.baseCommit().equals(sha)) {
            if (clean(worktree)) {
                throw new IllegalArgumentException("修复执行没有工作区变更");
            }
            git(worktree, "-c", "core.hooksPath=/dev/null", "add", "--all");
            git(worktree, "-c", "core.hooksPath=/dev/null", "-c", "commit.gpgsign=false",
                    "-c", "user.name=Titan Agent Node", "-c", "user.email=agent-node@titan.invalid",
                    "commit", "-m", "Agent 提交 Bug 修复 " + executionId);
            sha = head(worktree);
        }
        if (!clean(worktree) || !("%s %s".formatted(sha, binding.baseCommit()))
                .equals(git(worktree, "rev-list", "--parents", "-n", "1", sha))) {
            throw new IllegalArgumentException("修复工作区须包含基于派发提交的单个修复提交");
        }
        git(worktree, "-c", "core.hooksPath=/dev/null", "-c", "protocol.allow=never", "-c", "protocol.file.allow=always",
                "push", "--quiet", "--", mirror.toString(), sha + ":refs/titan/bug-fixes/" + executionId);
        return sha;
    }

    private Path commonDirectory(Path worktree) throws IOException, InterruptedException {
        return Path.of(git(worktree, "rev-parse", "--path-format=absolute", "--git-common-dir")).toRealPath();
    }

    private String git(Path worktree, String... arguments) throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("git", "-C", worktree.toString()));
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        var process = builder.start();
        var output = CompletableFuture.supplyAsync(() -> {
            try (var stream = process.getInputStream()) {
                return stream.readAllBytes();
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        });
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                throw new IOException("Git 工作区校验超时");
            }
            if (process.exitValue() != 0) {
                throw new IllegalArgumentException("Git 工作区或基准校验失败");
            }
            return new String(output.join(), StandardCharsets.UTF_8).strip();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
