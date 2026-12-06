package org.unreal.modelrouter.persistence.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
