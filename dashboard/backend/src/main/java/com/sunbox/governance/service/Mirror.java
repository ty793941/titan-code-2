package com.sunbox.governance.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class Mirror {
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

    public void requireFile(Path mirror, String sha, String relativePath, String field) {
        String entry = git(mirror, "ls-tree", "-z", "--full-tree", sha, "--", relativePath);
        int separator = entry.indexOf('\t');
        boolean regular = entry.startsWith("100644 blob ") || entry.startsWith("100755 blob ");
        if (!regular || separator < 0 || !entry.substring(separator + 1).equals(relativePath + '\0')) {
            throw new RuleViolation(422, "missing_spec_file", "提交中缺少常规规范文件", field);
        }
    }

    private String git(Path mirror, String... args) {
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
        try {
            Process process = builder.start();
            if (!process.waitFor(4, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new RuleViolation(503, "git_unavailable", "暂时无法核对 Git 证据");
            }
            try (var output = process.getInputStream()) {
                return process.exitValue() == 0 ? new String(output.readAllBytes(), StandardCharsets.UTF_8) : "";
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new RuleViolation(503, "git_unavailable", "暂时无法核对 Git 证据");
        } catch (IOException error) {
            throw new RuleViolation(503, "git_unavailable", "暂时无法核对 Git 证据");
        }
    }
}
