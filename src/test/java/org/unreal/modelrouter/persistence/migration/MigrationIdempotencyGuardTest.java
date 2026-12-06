package org.unreal.modelrouter.persistence.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 迁移脚本的幂等性守卫（issue #1536）。
 *
 * <p>{@code V6__jwt_account_soft_delete.sql} 是全仓唯一不带 {@code IF NOT EXISTS} 的加列脚本：
 * {@code baseline-on-migrate=true} 且目标库曾用 {@code ddl-auto=update} 建过该列时，V6 会以
 * {@code column already exists} 让应用启动失败。</p>
 *
 * <p>V6 已发布，Flyway 校验和冻结，不能就地改；这里用守卫保证「以后的脚本都写 IF NOT EXISTS」，
 * 并把 V6 显式列进冻结清单——清单只能缩短不能增长，除非有新的已发布脚本必须例外。</p>
 */
@DisplayName("迁移脚本的幂等性守卫")
class MigrationIdempotencyGuardTest {

    /** 已发布、校验和冻结、不能就地改的脚本。 */
    private static final List<String> FROZEN = List.of("V6__jwt_account_soft_delete.sql");

    private static final Pattern ADD_COLUMN_WITHOUT_GUARD = Pattern.compile(
            "(?i)^ALTER\\s+TABLE\\s+\\S+\\s+ADD\\s+COLUMN\\s+(?!IF\\s+NOT\\s+EXISTS)");
    private static final Pattern CREATE_TABLE_WITHOUT_GUARD = Pattern.compile(
            "(?i)^CREATE\\s+TABLE\\s+(?!IF\\s+NOT\\s+EXISTS)");

    /** 文件名里的迁移版本号：{@code V7__xxx.sql} → 7。 */
    private static final Pattern VERSION = Pattern.compile("(?i)^V(\\d+)__.+");

    @Test
    @DisplayName("除冻结清单外，ADD COLUMN / CREATE TABLE 一律带 IF NOT EXISTS")
    void migrationsAreIdempotent() throws Exception {
        Resource[] resources = new PathMatchingResourcePatternResolver()
                .getResources("classpath*:db/migration/*/*.sql");
        assertTrue(resources.length > 10, "应当扫描到迁移脚本，实际只有 " + resources.length + " 个");

        List<String> offenders = new ArrayList<>();
        for (Resource resource : resources) {
            String name = resource.getFilename();
            if (name == null || FROZEN.contains(name)) {
                continue;
            }
            Matcher versionMatcher = VERSION.matcher(name);
            // V1 是 Flyway 基线（全量建表，本身不幂等）；V6 冻结在清单里。V7 起一律要求幂等。
            if (versionMatcher.find() && Integer.parseInt(versionMatcher.group(1)) <= 6) {
                continue;
            }
            String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            for (String rawLine : sql.split("\\R")) {
                String line = rawLine.trim();
                if (line.startsWith("--") || line.isEmpty()) {
                    continue;
                }
                if (ADD_COLUMN_WITHOUT_GUARD.matcher(line).find()
                        || CREATE_TABLE_WITHOUT_GUARD.matcher(line).find()) {
                    offenders.add(name + ": " + line);
                }
            }
        }
        assertTrue(offenders.isEmpty(),
                "以下迁移语句缺少 IF NOT EXISTS，遇到已建过该结构的库会启动失败：\n" + String.join("\n", offenders));
    }

    @Test
    @DisplayName("反空转：V6 的写法确实会被本规则命中（所以它才在冻结清单里）")
    void v6WouldBeFlaggedByTheRule() throws Exception {
        Resource resource = new PathMatchingResourcePatternResolver()
                .getResource("classpath:db/migration/h2/V6__jwt_account_soft_delete.sql");
        String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean hit = sql.lines()
                .map(String::trim)
                .filter(line -> !line.startsWith("--"))
                .anyMatch(line -> ADD_COLUMN_WITHOUT_GUARD.matcher(line).find());
        assertTrue(hit, "正则识别不到 V6 的 ADD COLUMN，说明守卫是空转的");
    }
}
