package com.sunbox.governance.service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class Mirror {
    private static final int MAX_SPEC_BYTES = 256 * 1024;
    private final Path root;

    public Mirror(@Value("${governance.mirror-root}") Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public Path commit(String repositoryId, String sha) {
        Path mirror = root.resolve(Writes.digest(repositoryId) + ".git");
        if (Files.isSymbolicLink(mirror) || !Files.isDirectory(mirror)) {
            throw new RuleViolation(503, "mirror_unavailable", "已授权仓库的只读镜像尚未准备好");
        }
        if (!"commit".equals(git(mirror, "cat-file", "-t", sha).strip())) {
            throw new RuleViolation(422, "invalid_commit", "提交不存在或不是完整 Git 提交", "commit_sha");
        }
        return mirror;
    }

    public void requirePublishedChange(String repositoryId, String base, String sha, String executionId) {
        Path mirror = commit(repositoryId, sha);
        String ref = "refs/titan/bug-fixes/" + executionId;
        if (!sha.equals(git(mirror, "rev-parse", "--verify", ref).strip())
                || !("%s %s".formatted(sha, base)).equals(git(mirror, "rev-list", "--parents", "-n", "1", sha).strip())
                || git(mirror, "diff-tree", "--no-commit-id", "--name-only", "-r", base, sha).isBlank()) {
            throw new RuleViolation(422, "invalid_fix_commit", "需要当前执行发布的独立修复提交", "commit_sha");
        }
    }

    public String branchTip(Path repository, String branch) {
        String ref = "refs/heads/" + branch;
        if (gitBytes(repository, 1024, "check-ref-format", ref) == null) {
            throw new RuleViolation(422, "invalid_delivery_branch", "交付目标分支配置无效");
        }
        String tip = git(repository, "rev-parse", "--verify", ref).strip();
        if (!tip.matches("[0-9a-f]{40}|[0-9a-f]{64}")) {
            throw new RuleViolation(422, "delivery_branch_missing", "镜像中找不到交付目标分支");
        }
        return tip;
    }

    public boolean contains(Path repository, String ancestor, String candidate) {
        if (ancestor == null || !ancestor.matches("[0-9a-f]{40}|[0-9a-f]{64}")) {
            return false;
        }
        return gitBytes(repository, 1024, "merge-base", "--is-ancestor", ancestor, candidate) != null;
    }

    public Map<String, Object> describe(Path repository, String sha) {
        return Map.of("sha", sha, "subject", git(repository, "show", "-s", "--format=%s", sha).strip(),
                "authored_at", git(repository, "show", "-s", "--format=%aI", sha).strip(),
                "files", git(repository, "diff-tree", "--root", "-m", "--no-commit-id", "--name-only", "-r", sha)
                        .lines().filter(path -> !path.isBlank()).distinct().limit(100).toList());
    }

    public void requireFile(Path mirror, String sha, String relativePath, String field) {
        String entry = git(mirror, "ls-tree", "-z", "--full-tree", sha, "--", relativePath);
        int separator = entry.indexOf('\t');
        boolean regular = entry.startsWith("100644 blob ") || entry.startsWith("100755 blob ");
        if (!regular || separator < 0 || !entry.substring(separator + 1).equals(relativePath + '\0')) {
            throw new RuleViolation(422, "missing_spec_file", "提交中缺少常规规范文件", field);
        }
    }

    public String readFile(Path mirror, String sha, String relativePath, String field) {
        requireFile(mirror, sha, relativePath, field);
        byte[] bytes = gitBytes(mirror, MAX_SPEC_BYTES + 1, "cat-file", "blob", sha + ":" + relativePath);
        if (bytes == null) {
            throw new RuleViolation(503, "git_unavailable", "暂时无法读取规范文件", field);
        }
        if (bytes.length > MAX_SPEC_BYTES) {
            throw new RuleViolation(422, "spec_file_too_large", "单份规范文件不能超过 256 KiB", field);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            throw new RuleViolation(422, "invalid_spec_encoding", "规范文件必须使用 UTF-8 编码", field);
        }
    }

    private String git(Path mirror, String... args) {
        byte[] bytes = gitBytes(mirror, 8192, args);
        return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    private byte[] gitBytes(Path mirror, int limit, String... args) {
        var command = new ArrayList<>(List.of("git", "-c", "safe.directory=" + mirror,
                "--git-dir", mirror.toString()));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        var environment = builder.environment();
        environment.keySet().removeIf(key -> key.startsWith("GIT_"));
        environment.put("GIT_CONFIG_NOSYSTEM", "1");
        environment.put("GIT_CONFIG_GLOBAL", "/dev/null");
        environment.put("GIT_LITERAL_PATHSPECS", "1");
        environment.put("GIT_NO_REPLACE_OBJECTS", "1");
        environment.put("GIT_NO_LAZY_FETCH", "1");
        Process process = null;
        try {
            process = builder.start();
            var running = process;
            var read = new FutureTask<>(() -> {
                try (var output = running.getInputStream()) {
                    return output.readNBytes(limit);
                }
            });
            Thread.startVirtualThread(read);
            byte[] bytes = read.get(4, TimeUnit.SECONDS);
            if (bytes.length == limit) {
                return bytes;
            }
            if (!running.waitFor(1, TimeUnit.SECONDS)) {
                throw new RuleViolation(503, "git_unavailable", "暂时无法核对 Git 证据");
            }
            return running.exitValue() == 0 ? bytes : null;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new RuleViolation(503, "git_unavailable", "暂时无法核对 Git 证据");
        } catch (IOException | ExecutionException | java.util.concurrent.TimeoutException error) {
            throw new RuleViolation(503, "git_unavailable", "暂时无法核对 Git 证据");
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
