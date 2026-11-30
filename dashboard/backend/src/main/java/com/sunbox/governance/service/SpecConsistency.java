package com.sunbox.governance.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class SpecConsistency {
    private static final Pattern TASK = Pattern.compile("^\\s*[-*]\\s+\\[[ xX]\\]\\s+(T[0-9]{3,})\\b(.*)$");
    private static final Pattern ACCEPTANCE = Pattern.compile("验收|通过标准|acceptance|成功标准", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEPENDENCIES = Pattern.compile("(?:依赖|depends\\s+on|dependencies)\\s*[:：]?\\s*(.*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_ID = Pattern.compile("(?<![A-Za-z0-9])T[0-9]{3,}\\b");
    private static final Pattern REQUIREMENT = Pattern.compile("(?<![A-Za-z0-9])(?:FR|NFR|SC)-[0-9]{3,}\\b");
    private static final Pattern FENCE = Pattern.compile("^\\s*(?:```|~~~)");

    record Finding(String ruleId, String severity, String filePath, int lineNumber, String taskId, String message) {
        boolean blocking() {
            return "error".equals(severity);
        }
    }

    private record TaskLine(String id, int line, StringBuilder description) {}

    private SpecConsistency() {}

    static List<Finding> inspect(String specPath, String spec, String planPath, String plan, String tasksPath, String tasks) {
        List<Finding> findings = new ArrayList<>();
        List<TaskLine> taskLines = taskLines(tasks);
        Map<String, TaskLine> taskIds = new LinkedHashMap<>();
        if (taskLines.isEmpty()) {
            findings.add(new Finding("TASKS_MISSING", "error", tasksPath, 1, "", "未发现符合 Spec Kit 格式的任务"));
        }
        int expected = 1;
        for (var task : taskLines) {
            if (taskIds.putIfAbsent(task.id(), task) != null) {
                findings.add(new Finding("TASK_DUPLICATE", "error", tasksPath, task.line(), task.id(), "任务 ID 重复"));
            } else {
                String expectedId = String.format(Locale.ROOT, "T%03d", expected++);
                if (!task.id().equals(expectedId)) {
                    findings.add(new Finding("TASK_NUMBER_DRIFT", "warning", tasksPath, task.line(), task.id(),
                            "当前顺序期望任务编号 " + expectedId));
                }
            }
            if (!ACCEPTANCE.matcher(task.description()).find()) {
                findings.add(new Finding("TASK_ACCEPTANCE_MISSING", "error", tasksPath, task.line(), task.id(), "任务未标注验收标准"));
            }
        }
        for (var task : taskLines) {
            var dependencies = DEPENDENCIES.matcher(task.description());
            while (dependencies.find()) {
                checkDependencies(dependencies.group(1), findings, tasksPath, task.line(), task.id(), taskIds);
            }
        }
        checkDependencySection(planPath, plan, findings, taskIds);
        checkDependencySection(tasksPath, tasks, findings, taskIds);
        if (!ACCEPTANCE.matcher(spec).find()) {
            findings.add(new Finding("SPEC_ACCEPTANCE_MISSING", "error", specPath, 1, "", "规范缺少验收标准"));
        }
        String implementedTasks = taskLines.stream().map(task -> task.description().toString())
                .collect(java.util.stream.Collectors.joining("\n"));
        var referenced = new java.util.HashSet<String>();
        REQUIREMENT.matcher(implementedTasks).results().forEach(match -> referenced.add(match.group()));
        String[] specLines = spec.split("\\R", -1);
        for (int index = 0; index < specLines.length; index++) {
            var requirement = REQUIREMENT.matcher(specLines[index]);
            if (requirement.find() && !referenced.contains(requirement.group())) {
                findings.add(new Finding("REQUIREMENT_UNMAPPED", "warning", specPath, index + 1, "",
                        "任务未显式关联规范条目 " + requirement.group()));
            }
        }
        return findings;
    }

    private static List<TaskLine> taskLines(String markdown) {
        List<TaskLine> tasks = new ArrayList<>();
        String[] lines = markdown.split("\\R", -1);
        TaskLine previous = null;
        boolean fenced = false;
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            if (FENCE.matcher(line).find()) {
                fenced = !fenced;
                previous = null;
                continue;
            }
            if (fenced) {
                continue;
            }
            var task = TASK.matcher(line);
            if (task.matches()) {
                previous = new TaskLine(task.group(1), index + 1, new StringBuilder(task.group(2)));
                tasks.add(previous);
            } else if (previous != null && (line.startsWith("  ") || line.startsWith("\t"))) {
                previous.description().append('\n').append(line.strip());
            } else if (!line.isBlank()) {
                previous = null;
            }
        }
        return tasks;
    }

    private static void checkDependencySection(String path, String markdown, List<Finding> findings, Map<String, TaskLine> tasks) {
        String[] lines = markdown.split("\\R", -1);
        boolean section = false;
        boolean fenced = false;
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index].strip();
            if (FENCE.matcher(line).find()) {
                fenced = !fenced;
                continue;
            }
            if (fenced) {
                continue;
            }
            if (line.startsWith("#")) {
                section = DEPENDENCIES.matcher(line).find();
            } else if (section && !TASK.matcher(line).matches()) {
                checkDependencies(line, findings, path, index + 1, "", tasks);
            }
        }
    }

    private static void checkDependencies(String line, List<Finding> findings, String path, int lineNumber,
            String ownerTask, Map<String, TaskLine> tasks) {
        var references = TASK_ID.matcher(line);
        while (references.find()) {
            String dependency = references.group();
            if (dependency.equals(ownerTask) || !tasks.containsKey(dependency)) {
                findings.add(new Finding("DEPENDENCY_UNRESOLVED", "error", path, lineNumber, ownerTask,
                        dependency.equals(ownerTask) ? "任务引用自身作为依赖" : "依赖任务不存在 " + dependency));
            }
        }
    }
}
