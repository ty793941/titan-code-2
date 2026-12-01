import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 校验全局 GFR 编号与 Spec 的双向追踪关系。 */
public class ValidateRequirements {
    private static final Pattern GLOBAL_ROW = Pattern.compile("^\\|\\s*(GFR-\\d{3})\\s*\\|");
    private static final Pattern GFR = Pattern.compile("\\bGFR-\\d{3}\\b");

    public static void main(String[] args) throws IOException {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        Path globalFile = root.resolve("docs/FUNCTIONAL-REQUIREMENTS.md");
        Path specRoot = root.resolve("specs");
        if (!Files.isRegularFile(globalFile)) {
            System.err.println("缺少全局需求文档: " + globalFile);
            System.exit(1);
        }

        List<String> globalIds = new ArrayList<>();
        for (String line : read(globalFile)) {
            Matcher row = GLOBAL_ROW.matcher(line);
            if (row.find()) {
                globalIds.add(row.group(1));
            }
        }

        Set<String> duplicates = duplicates(globalIds);
        if (!duplicates.isEmpty()) {
            System.err.println("全局需求编号重复: " + String.join(", ", duplicates));
        }

        Set<String> referenced = new LinkedHashSet<>();
        List<String> unknownMessages = new ArrayList<>();
        if (Files.isDirectory(specRoot)) {
            try (var paths = Files.walk(specRoot)) {
                for (Path spec : paths.filter(path -> path.getFileName().toString().equals("spec.md")).sorted().toList()) {
                    Set<String> refs = new TreeSet<>();
                    Matcher matcher = GFR.matcher(String.join("\n", read(spec)));
                    while (matcher.find()) {
                        refs.add(matcher.group());
                    }
                    referenced.addAll(refs);
                    Set<String> unknown = new TreeSet<>(refs);
                    unknown.removeAll(globalIds);
                    if (!unknown.isEmpty()) {
                        unknownMessages.add(spec.relativize(root).toString() + " 引用了未登记编号: "
                                + String.join(", ", unknown));
                    }
                }
            }
        }

        Set<String> missing = new TreeSet<>(globalIds);
        missing.removeAll(referenced);
        if (!missing.isEmpty()) {
            System.err.println("缺少 Spec 映射: " + String.join(", ", missing));
        }
        unknownMessages.forEach(System.err::println);

        System.out.println("全局需求数量: " + globalIds.size());
        System.out.println("Spec 引用数量: " + referenced.size());
        Set<String> mapped = new TreeSet<>(globalIds);
        mapped.retainAll(referenced);
        System.out.println("已映射需求: " + mapped.size());

        if (!duplicates.isEmpty() || !missing.isEmpty() || !unknownMessages.isEmpty()) {
            System.exit(1);
        }
    }

    private static List<String> read(Path path) throws IOException {
        return Files.readAllLines(path, StandardCharsets.UTF_8);
    }

    private static Set<String> duplicates(List<String> values) {
        Set<String> seen = new LinkedHashSet<>();
        Set<String> duplicate = new TreeSet<>();
        for (String value : values) {
            if (!seen.add(value)) {
                duplicate.add(value);
            }
        }
        return duplicate;
    }
}
