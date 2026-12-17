package org.unreal.modelrouter.persistence.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 新增数据库迁移必须使用「不阻塞在线写入」的约束写法（#1504）。
 *
 * <p>PostgreSQL 的 {@code ALTER TABLE ... ADD CONSTRAINT} 会取 ACCESS EXCLUSIVE 锁并做全表校验：
 * 大表上升级期间写入全部阻塞，部署窗口被拖长。正确写法是两段式：</p>
 *
 * <pre>
 * ALTER TABLE t ADD CONSTRAINT c CHECK (...) NOT VALID;
 * ALTER TABLE t VALIDATE CONSTRAINT c;
 * </pre>
 *
 * <p>本测试只约束「版本号大于基线」的迁移文件：历史迁移已在各部署环境执行过，
 * 修改它们会触发 Flyway checksum 校验失败，因此把基线之前的文件登记为豁免。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.4
 */
@DisplayName("数据库迁移的锁面约定（#1504）")
class MigrationLockGuardTest {

    /** 结构迁移的最大版本号；V26 起是数据/索引迁移，不再受「新增约束必须 NOT VALID」约束（#1603）。 */
    private static final int BASELINE_MAX_VERSION = 25;

    private static final Path POSTGRES_DIR = Path.of("src/main/resources/db/migration/postgres");

    private static final Pattern VERSION = Pattern.compile("^V(\\d+)__.*\\.sql$");

    private static final Pattern EXECUTABLE_INDEX = Pattern.compile(
            "(?i)\\bcreate\\s+(?:unique\\s+)?index\\s+(concurrently\\s+)?(if\\s+not\\s+exists\\s+)?"
                    + "(\"[^\"]+\"|[a-z_][a-z0-9_]*)\\s+on\\b");

    private static final Pattern MANUAL_CONCURRENT_INDEX = Pattern.compile(
            "(?i)\\bcreate\\s+(?:unique\\s+)?index\\s+concurrently\\s+(?:if\\s+not\\s+exists\\s+)?"
                    + "(\"[^\"]+\"|[a-z_][a-z0-9_]*)\\s+on\\b");

    @Test
    @DisplayName("基线之后新增的迁移用 NOT VALID 加约束")
    void newMigrationsUseNotValidConstraint() throws IOException {
        List<String> offenders = new ArrayList<>();

        try (Stream<Path> files = Files.list(POSTGRES_DIR)) {
            for (Path file : files.toList()) {
                Matcher m = VERSION.matcher(file.getFileName().toString());
                if (!m.matches()) {
                    continue;
                }
                int version = Integer.parseInt(m.group(1));
                if (version <= BASELINE_MAX_VERSION) {
                    continue;
                }
                String sql = Files.readString(file, StandardCharsets.UTF_8);
                if (addsConstraintWithoutNotValid(sql)) {
                    offenders.add(file.getFileName().toString());
                }
            }
        }

        assertThat(offenders)
                .as("新增迁移里的 ADD CONSTRAINT 必须带 NOT VALID（见 docs/zh/deployment/production.md 的迁移锁窗口一节）")
                .isEmpty();
    }

    @Test
    @DisplayName("判定函数能识别出真正违规的写法（反空转）")
    void detectorIsNotVacuous() {
        assertThat(addsConstraintWithoutNotValid(
                "ALTER TABLE t ADD CONSTRAINT c CHECK (x > 0) NOT VALID;"))
                .isFalse();
        assertThat(addsConstraintWithoutNotValid(
                "ALTER TABLE t ADD CONSTRAINT c CHECK (x > 0);"))
                .isTrue();
        assertThat(addsConstraintWithoutNotValid(
                "ALTER TABLE t ADD CONSTRAINT c FOREIGN KEY (a) REFERENCES b (id) NOT VALID;\n"
                        + "ALTER TABLE t VALIDATE CONSTRAINT c;"))
                .isFalse();
    }

    @Test
    @DisplayName("基线之后的索引迁移必须交代并发建索引，或手工预建方式")
    void indexMigrationsExplainConcurrentBuild() throws IOException {
        List<String> offenders = new ArrayList<>();

        try (Stream<Path> files = Files.list(POSTGRES_DIR)) {
            for (Path file : files.toList()) {
                Matcher m = VERSION.matcher(file.getFileName().toString());
                if (!m.matches()) {
                    continue;
                }
                if (Integer.parseInt(m.group(1)) <= BASELINE_MAX_VERSION) {
                    continue;
                }
                String sql = Files.readString(file, StandardCharsets.UTF_8);
                if (hasBlockingIndexWithoutGuidance(sql)) {
                    offenders.add(file.getFileName().toString());
                }
            }
        }

        assertThat(offenders)
                .as("PostgreSQL 的 CREATE INDEX 会阻塞写入；新迁移必须在脚本里写明 CONCURRENTLY 预建方式（#1581）")
                .isEmpty();
    }

    @Test
    @DisplayName("索引判定函数能识别出真正缺少并发说明的写法（反空转）")
    void indexDetectorIsNotVacuous() {
        assertThat(hasBlockingIndexWithoutGuidance(
                "create index idx_a on t (a);"))
                .isTrue();
        assertThat(hasBlockingIndexWithoutGuidance(
                "-- 先手工执行 CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_a ON t (a);\n"
                        + "create index if not exists idx_a on t (a);"))
                .isFalse();
        assertThat(hasBlockingIndexWithoutGuidance("alter table t add column c int;"))
                .isFalse();
    }

    @Test
    @DisplayName("索引判定要求每条正文索引都有同名的注释 CONCURRENTLY 预建指引（#1945）")
    void indexDetectorRequiresMatchingConcurrentGuidancePerIndex() {
        assertThat(hasBlockingIndexWithoutGuidance(
                "-- Flyway 事务里不能使用 CONCURRENTLY。\n"
                        + "create index if not exists idx_a on t (a);"))
                .as("注释里只出现 CONCURRENTLY 字样，没有可执行的预建命令")
                .isTrue();
        assertThat(hasBlockingIndexWithoutGuidance(
                "-- CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_a ON t (a);\n"
                        + "create index if not exists idx_a on t (a);\n"
                        + "create index if not exists idx_b on t (b);"))
                .as("同一迁移有两条正文索引，只为 idx_a 给了预建指引")
                .isTrue();
        assertThat(hasBlockingIndexWithoutGuidance(
                "-- CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_a ON t (a);\n"
                        + "create index idx_a on t (a);"))
                .as("正文缺少 IF NOT EXISTS，手工预建后应用迁移会因索引已存在失败")
                .isTrue();
        assertThat(hasBlockingIndexWithoutGuidance(
                "-- 手工预建（行内换行同 V31）：\n"
                        + "--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_a\n"
                        + "--       ON t (a);\n"
                        + "create index if not exists idx_a\n"
                        + "    on t (a);"))
                .as("注释与正文都跨行书写，但索引名一致")
                .isFalse();
        assertThat(hasBlockingIndexWithoutGuidance(
                "/* CREATE INDEX CONCURRENTLY idx_a ON t (a); */\n"
                        + "CREATE INDEX IF NOT EXISTS idx_A ON t (a);"))
                .as("块注释中的手工命令与正文索引名大小写不敏感匹配")
                .isFalse();
        assertThat(hasBlockingIndexWithoutGuidance(
                "insert into audit_log (message) values ('create index idx_a on t (a)');"))
                .as("字符串字面量里的 CREATE INDEX 不是一条可执行建索引语句")
                .isFalse();
    }

    /**
     * 判断一段 SQL 是否含「会阻塞写入且没有交代并发建法」的 CREATE INDEX（#1581）。
     *
     * <p>Flyway 在事务里执行迁移，脚本正文不能直接写 CONCURRENTLY；约定是在注释里给出
     * 手工预建命令（含 CONCURRENTLY），正文用 IF NOT EXISTS 跳过已建好的索引。
     * 从 #1945 起按条校验：先剥掉注释与字符串字面量，正文每条非 CONCURRENTLY 的
     * CREATE INDEX 都必须带 IF NOT EXISTS，并在注释中找到同名（大小写不敏感）的
     * CREATE INDEX CONCURRENTLY … ON 预建命令；只在注释里出现 CONCURRENTLY 字样不算。</p>
     */
    static boolean hasBlockingIndexWithoutGuidance(String sql) {
        if (sql == null || sql.isBlank()) {
            return false;
        }
        StringBuilder comments = new StringBuilder();
        String executable = extractExecutableSql(sql, comments);
        Set<String> guidedIndexNames = manualConcurrentIndexNames(comments.toString());
        Matcher index = EXECUTABLE_INDEX.matcher(executable);
        while (index.find()) {
            if (index.group(1) != null) {
                continue;
            }
            if (index.group(2) == null) {
                return true;
            }
            if (!guidedIndexNames.contains(normalizeIndexName(index.group(3)))) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> manualConcurrentIndexNames(String comments) {
        Set<String> names = new HashSet<>();
        Matcher guidance = MANUAL_CONCURRENT_INDEX.matcher(comments);
        while (guidance.find()) {
            names.add(normalizeIndexName(guidance.group(1)));
        }
        return names;
    }

    private static String normalizeIndexName(String raw) {
        String name = raw;
        if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
            name = name.substring(1, name.length() - 1).replace("\"\"", "\"");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * 取出注释文本（行注释与可嵌套的块注释），并把注释与字符串字面量从可执行 SQL 中抹掉。
     * 抹掉的部分保留换行，避免把跨行语句粘成一条。
     */
    private static String extractExecutableSql(String sql, StringBuilder comments) {
        StringBuilder executable = new StringBuilder(sql.length());
        int length = sql.length();
        int i = 0;
        while (i < length) {
            char c = sql.charAt(i);
            char next = i + 1 < length ? sql.charAt(i + 1) : '\0';
            if (c == '-' && next == '-') {
                int end = i + 2;
                while (end < length && sql.charAt(end) != '\n') {
                    end++;
                }
                comments.append(sql, i + 2, end).append('\n');
                blankOut(executable, sql, i, end);
                i = end;
            } else if (c == '/' && next == '*') {
                int depth = 1;
                int end = i + 2;
                while (end < length && depth > 0) {
                    char current = sql.charAt(end);
                    char following = end + 1 < length ? sql.charAt(end + 1) : '\0';
                    if (current == '/' && following == '*') {
                        depth++;
                        end += 2;
                    } else if (current == '*' && following == '/') {
                        depth--;
                        end += 2;
                    } else {
                        end++;
                    }
                }
                int bodyEnd = depth == 0 ? end - 2 : end;
                comments.append(sql, i + 2, Math.max(i + 2, bodyEnd)).append('\n');
                blankOut(executable, sql, i, end);
                i = end;
            } else if (c == '\'') {
                int end = i + 1;
                while (end < length) {
                    if (sql.charAt(end) == '\'') {
                        if (end + 1 < length && sql.charAt(end + 1) == '\'') {
                            end += 2;
                            continue;
                        }
                        end++;
                        break;
                    }
                    end++;
                }
                blankOut(executable, sql, i, end);
                i = end;
            } else if (c == '"') {
                int end = i + 1;
                while (end < length) {
                    if (sql.charAt(end) == '"') {
                        if (end + 1 < length && sql.charAt(end + 1) == '"') {
                            end += 2;
                            continue;
                        }
                        end++;
                        break;
                    }
                    end++;
                }
                executable.append(sql, i, end);
                i = end;
            } else {
                executable.append(c);
                i++;
            }
        }
        return executable.toString();
    }

    private static void blankOut(StringBuilder target, String sql, int from, int to) {
        for (int i = from; i < to; i++) {
            target.append(sql.charAt(i) == '\n' ? '\n' : ' ');
        }
    }

    /**
     * 判断一段 SQL 是否含「ADD CONSTRAINT 但未带 NOT VALID」的语句。
     *
     * <p>按分号切句后逐句判断：{@code ADD CONSTRAINT} 与 {@code NOT VALID} 必须在同一句里。</p>
     */
    static boolean addsConstraintWithoutNotValid(String sql) {
        if (sql == null || sql.isBlank()) {
            return false;
        }
        for (String statement : sql.split(";")) {
            String normalized = statement.replaceAll("--[^\\n]*", " ").toUpperCase();
            if (normalized.contains("ADD CONSTRAINT") && !normalized.contains("NOT VALID")) {
                return true;
            }
        }
        return false;
    }
}
