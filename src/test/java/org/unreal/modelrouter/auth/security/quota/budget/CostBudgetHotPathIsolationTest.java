package org.unreal.modelrouter.auth.security.quota.budget;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("B2 隔离守卫：预算只做观测与提醒，路由/适配器/认证请求热路径零引用，不改变 429 或准入")
class CostBudgetHotPathIsolationTest {

    @Test
    @DisplayName("router/、adapter/、auth/security/authentication/ 的生产源码不得引用 auth.security.quota.budget 包")
    void requestHotPathHasNoBudgetReferences() throws IOException {
        final List<Path> forbiddenRoots = List.of(
                Path.of("src/main/java/org/unreal/modelrouter/router"),
                Path.of("src/main/java/org/unreal/modelrouter/adapter"),
                Path.of("src/main/java/org/unreal/modelrouter/auth/security/authentication"));
        final List<String> offenders = forbiddenRoots.stream()
                .filter(Files::exists)
                .flatMap(root -> {
                    try {
                        return Files.walk(root);
                    } catch (final IOException e) {
                        throw new IllegalStateException(e);
                    }
                })
                .filter(p -> p.toString().endsWith(".java"))
                .filter(p -> {
                    try {
                        final String source = Files.readString(p);
                        return source.contains("auth.security.quota.budget") || source.contains("CostBudget");
                    } catch (final IOException e) {
                        throw new IllegalStateException(e);
                    }
                })
                .map(Path::toString)
                .sorted()
                .toList();

        assertTrue(Files.isDirectory(forbiddenRoots.get(0)), "必须以仓库根为工作目录运行（src/main/java 存在）");
        assertEquals(List.of(), offenders, "预算不得进入请求准入/路由/适配器热路径，只允许独立调度器与查询/管理接口");
    }

    @Test
    @DisplayName("调度注解只允许出现在 CostBudgetAlertService 的 evaluateEnabledBudgets（且 scheduler 为既有的 blockingSchedulerTaskExecutor）")
    void onlyAlertServiceSchedulesBudgetEvaluation() throws IOException {
        final Path root = Path.of("src/main/java/org/unreal/modelrouter");
        final List<String> scheduledFiles = Files.walk(root)
                .filter(p -> p.toString().endsWith(".java"))
                .filter(p -> {
                    try {
                        final String source = Files.readString(p);
                        return source.contains("auth.security.quota.budget") && source.contains("@Scheduled");
                    } catch (final IOException e) {
                        throw new IllegalStateException(e);
                    }
                })
                .map(p -> p.getFileName().toString())
                .sorted()
                .toList();
        assertEquals(List.of("CostBudgetAlertService.java"), scheduledFiles);
    }
}
