package org.unreal.modelrouter.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * K8s 制品清单断言（#165）。
 *
 * <p>锁定的都是「部署期造成真实故障、但普通单元测试覆盖不到」的关系：探针路径与容器端口、
 * 停机宽限期与优雅停机相位的匹配、非 root 运行、PDB 存在性、共享态开关是否随制品一起下发。
 * 改动清单若破坏这些关系，会在这里失败，而不是等线上滚动升级时才暴露。</p>
 *
 * <p>渲染层面的正确性（overlay 覆盖、patch 是否生效）由 {@code kubectl kustomize} 验证，
 * 不在此处重复——这里只解析未渲染的纯 YAML 源文件。</p>
 *
 * @author JAiRouter Team
 * @since 3.2.4
 */
class K8sManifestTest {

    private static final Path BASE = Paths.get("deploy", "k8s", "base");

    /**
     * 迁移 Job 的独立 kustomization 目录（issue #1111）。
     *
     * <p>Job 必须早于 Deployment 完成，而 kustomize 不保证 apply 顺序，所以它被移出 base、
     * 由 deploy/k8s/apply.sh 按「apply migrate → wait → apply base」串起来。</p>
     */
    private static final Path MIGRATE = Paths.get("deploy", "k8s", "migrate");

    /** 与 config/common/server.yml 的 spring.lifecycle.timeout-per-shutdown-phase 一致 */
    private static final long SHUTDOWN_PHASE_SECONDS = 30L;

    /** Dockerfile 中的非 root uid */
    private static final long NON_ROOT_UID = 10010L;

    @Test
    @DisplayName("Deployment：探针指向 health 分组路径，且端口与容器监听一致")
    void probesUseHealthGroupsOnContainerPort() throws IOException {
        Map<String, Object> container = firstContainer("deployment.yaml");

        List<Object> ports = asList(container.get("ports"));
        Map<String, Object> httpPort = asMap(ports.get(0));
        assertEquals(8080, httpPort.get("containerPort"), "容器端口必须与探针/Service 一致");
        assertEquals("http", httpPort.get("name"));

        assertEquals("/actuator/health/liveness", probePath(container, "livenessProbe"));
        assertEquals("/actuator/health/readiness", probePath(container, "readinessProbe"));
        // 冷启动可能久于 liveness 的 initialDelay，用 startupProbe 兜住
        assertEquals("/actuator/health/liveness", probePath(container, "startupProbe"));
    }

    @Test
    @DisplayName("Deployment：停机宽限期大于优雅停机相位，否则 kubelet 会先 SIGKILL")
    void terminationGraceExceedsShutdownPhase() throws IOException {
        Map<String, Object> podSpec = podSpec("deployment.yaml");
        Number grace = (Number) podSpec.get("terminationGracePeriodSeconds");
        assertNotNull(grace, "必须显式设置 terminationGracePeriodSeconds");
        assertTrue(grace.longValue() > SHUTDOWN_PHASE_SECONDS,
                "terminationGracePeriodSeconds(" + grace + "s) 必须大于 "
                        + "spring.lifecycle.timeout-per-shutdown-phase(" + SHUTDOWN_PHASE_SECONDS + "s)，"
                        + "否则在途 AI 流式响应会被截断");
    }

    @Test
    @DisplayName("Deployment：以非 root 运行并丢弃全部 capabilities")
    void runsAsNonRootWithoutPrivileges() throws IOException {
        Map<String, Object> podSpec = podSpec("deployment.yaml");
        Map<String, Object> podSecurity = asMap(podSpec.get("securityContext"));
        assertEquals(Boolean.TRUE, podSecurity.get("runAsNonRoot"));
        assertEquals(NON_ROOT_UID, ((Number) podSecurity.get("runAsUser")).longValue());

        Map<String, Object> containerSecurity = asMap(firstContainer("deployment.yaml").get("securityContext"));
        assertEquals(Boolean.FALSE, containerSecurity.get("allowPrivilegeEscalation"));
        assertTrue(asMap(containerSecurity.get("capabilities")).containsKey("drop"),
                "应丢弃全部 capabilities");
    }

    @Test
    @DisplayName("Deployment：注入 POD_NAME，供副本标识与多副本自检使用")
    void injectsPodNameFromDownwardApi() throws IOException {
        List<Object> env = asList(firstContainer("deployment.yaml").get("env"));
        Map<String, Object> podName = null;
        for (Object item : env) {
            Map<String, Object> entry = asMap(item);
            if ("POD_NAME".equals(entry.get("name"))) {
                podName = entry;
            }
        }
        assertNotNull(podName, "必须注入 POD_NAME：InstanceIdentity 用它给本副本产物命名，"
                + "多副本自检也依赖它判定是否处于多副本环境");
        Map<String, Object> valueFrom = asMap(podName.get("valueFrom"));
        Map<String, Object> fieldRef = asMap(valueFrom.get("fieldRef"));
        assertEquals("metadata.name", fieldRef.get("fieldPath"));
    }

    @Test
    @DisplayName("PodDisruptionBudget 存在且设置了 minAvailable")
    void disruptionBudgetProtectsAvailability() throws IOException {
        Map<String, Object> pdb = findDoc("pdb.yaml", "PodDisruptionBudget");
        Map<String, Object> spec = asMap(pdb.get("spec"));
        assertNotNull(spec.get("minAvailable"),
                "节点驱逐/滚动升级时必须保证最小可用副本数");
    }

    @Test
    @DisplayName("迁移 Job 用专用入口（migrate profile），且不再用超时兜底")
    void migrationJobUsesDedicatedEntryWithoutDeadline() throws IOException {
        // issue #1111：Job 已移出 base，独立在 deploy/k8s/migrate/，由 apply.sh 保证顺序。
        Map<String, Object> job = findDocIn(MIGRATE, "migration-job.yaml", "Job");
        Map<String, Object> spec = asMap(job.get("spec"));

        // issue #193：有了真正的 migrate-only 入口（跑完即退出、退出码反映成败），
        // 「跑满 N 秒强制终止」的兜底就必须去掉 —— 它会把迁移失败伪装成超时，成败无从判读。
        assertNull(spec.get("activeDeadlineSeconds"),
                "有独立 migrate-only 入口后不应再设 activeDeadlineSeconds："
                        + "它会把迁移失败伪装成超时，Job 的成败无从判读");

        assertNotNull(spec.get("ttlSecondsAfterFinished"),
                "已完成的 Job 应自动清理");

        Map<String, Object> podSpec = asMap(asMap(spec.get("template")).get("spec"));
        Map<String, Object> container = asMap(asList(podSpec.get("containers")).get(0));
        String profiles = null;
        for (Object item : asList(container.get("env"))) {
            Map<String, Object> entry = asMap(item);
            if ("SPRING_PROFILES_ACTIVE".equals(entry.get("name"))) {
                profiles = String.valueOf(entry.get("value"));
            }
        }
        assertNotNull(profiles, "迁移 Job 必须显式设置 SPRING_PROFILES_ACTIVE");
        assertTrue(profiles.contains("migrate"),
                "迁移 Job 应通过 migrate profile 走专用入口，实际: " + profiles);
    }

    @Test
    @DisplayName("ConfigMap 随制品下发多副本必开的共享态开关")
    void configMapEnablesSharedStateSwitches() throws IOException {
        Map<String, Object> configMap = findDoc("configmap.yaml", "ConfigMap", "jairouter-config-files");
        String applicationYml = String.valueOf(asMap(configMap.get("data")).get("application.yml"));

        // 与 MultiReplicaSharedStateGate.SHARED_STATE_SWITCHES 对齐
        String[] requiredSwitches = {
            "jairouter.security.jwt.blacklist.redis.enabled",
            "jairouter.security.jwt.persistence.redis.enabled",
            "jairouter.security.cache.redis.enabled",
            "jairouter.quota.distributed.enabled",
            "jairouter.persistence.redis.enabled",
            "jairouter.ratelimit.distributed.enabled",
            "jairouter.semantic-cache.redis.enabled",
        };
        for (String key : requiredSwitches) {
            String leaf = key.substring(key.lastIndexOf('.') + 1);
            assertTrue(applicationYml.contains(leaf),
                    "多副本必开开关应随制品下发: " + key);
        }
    }

    @Test
    @DisplayName("base：自带共享数据库，否则多副本就是各存各的数据（#1109）")
    void baseShipsSharedDatabase() throws IOException {
        List<Object> resources = asList(kustomization("base").get("resources"));
        List<String> names = new ArrayList<>();
        for (Object item : resources) {
            names.add(String.valueOf(item));
        }
        assertTrue(names.contains("postgres.yaml"),
                "base 必须下发共享 PostgreSQL：多副本下各 Pod 各用 H2 时，"
                        + "在 A 副本建的 API Key 在 B 副本不存在（issue #1109）。实际: " + names);

        Map<String, Object> configMap = findDoc("configmap.yaml", "ConfigMap", "jairouter-config");
        Map<String, Object> data = asMap(configMap.get("data"));
        String databaseUrl = String.valueOf(data.get("DATABASE_URL"));
        assertTrue(databaseUrl.startsWith("jdbc:postgresql://"),
                "jairouter-config 的 DATABASE_URL 必须指向 PostgreSQL，实际: " + databaseUrl);
        assertTrue(String.valueOf(data.get("DATABASE_USERNAME")).length() > 0,
                "DATABASE_USERNAME 必须随 ConfigMap 下发");

        // 密码不能出现在 ConfigMap 里，必须走 Secret。
        assertNull(data.get("DATABASE_PASSWORD"),
                "密码不得写进 ConfigMap，应由 Secret 注入");
        boolean passwordFromSecret = false;
        for (Object item : asList(firstContainer("deployment.yaml").get("env"))) {
            Map<String, Object> entry = asMap(item);
            if (!"DATABASE_PASSWORD".equals(entry.get("name"))) {
                continue;
            }
            Map<String, Object> secretRef = asMap(asMap(entry.get("valueFrom")).get("secretKeyRef"));
            assertEquals("jairouter-postgres", secretRef.get("name"),
                    "DATABASE_PASSWORD 应引用 postgres.yaml 里的 Secret");
            assertEquals("POSTGRES_PASSWORD", secretRef.get("key"));
            passwordFromSecret = true;
        }
        assertTrue(passwordFromSecret, "Deployment 必须从 Secret 注入 DATABASE_PASSWORD");
    }

    @Test
    @DisplayName("base：不含迁移 Job，避免与 Deployment 抢 DDL（#1111）")
    void baseDoesNotShipMigrationJob() throws IOException {
        List<Object> resources = asList(kustomization("base").get("resources"));
        List<String> names = new ArrayList<>();
        for (Object item : resources) {
            names.add(String.valueOf(item));
        }
        assertTrue(!names.contains("migration-job.yaml"),
                "迁移 Job 不得出现在 base：kubectl apply 不保证顺序，"
                        + "Deployment 会先起来各跑各的 Flyway。它应在 deploy/k8s/migrate 独立应用。实际: " + names);
        assertTrue(!Files.exists(BASE.resolve("migration-job.yaml")),
                "migration-job.yaml 不应留在 base 目录（K8sManifestTest 也从 migrate 目录读它）");
    }

    @Test
    @DisplayName("migrate：独立 kustomization 只包含迁移 Job")
    void migrateKustomizationIsStandalone() throws IOException {
        List<Object> resources = asList(kustomization("migrate").get("resources"));
        List<String> names = new ArrayList<>();
        for (Object item : resources) {
            names.add(String.valueOf(item));
        }
        // #1602：Job 引用了 serviceaccountName，kustomization 必须把它一起带上（只允许这一个额外项）
        assertEquals(List.of("migration-job.yaml", "../base/serviceaccount.yaml"), names,
                "migrate 目录应只有迁移 Job 与它引用的 ServiceAccount：混进 Deployment 就又回到「谁先谁后看运气」");
        assertEquals("jairouter", kustomization("migrate").get("namespace"),
                "migrate 与 base 必须同一 namespace，否则 Job 读不到 base 的 ConfigMap/Secret");
    }

    @Test
    @DisplayName("base 与 migrate 使用同一镜像版本，避免升级期间版本错位（#1465）")
    void baseAndMigrateShareSameImageTag() throws IOException {
        final String deploymentImage = String.valueOf(firstContainer("deployment.yaml").get("image"));
        final Map<String, Object> job = findDocIn(MIGRATE, "migration-job.yaml", "Job");
        final Map<String, Object> jobSpec = asMap(asMap(job.get("spec")).get("template"));
        final Map<String, Object> jobPodSpec = asMap(jobSpec.get("spec"));
        final String jobImage = String.valueOf(asMap(asList(jobPodSpec.get("containers")).get(0)).get("image"));

        assertEquals(deploymentImage, jobImage,
                "Deployment 与迁移 Job 必须同版本：版本错位时迁移脚本与运行时 schema 对不上");
        assertTrue(!deploymentImage.endsWith(":latest"),
                "K8s 清单要固定版本号而不是 latest，滚动升级才可追溯到具体镜像");
    }

    // ---------- 辅助 ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> kustomization(final String dirName) throws IOException {
        Path file = Paths.get("deploy", "k8s", dirName, "kustomization.yaml");
        assertTrue(Files.exists(file), "kustomization 不存在: " + file.toAbsolutePath());
        Object doc = new Yaml().load(Files.readString(file));
        assertTrue(doc instanceof Map, "kustomization 应解析为映射: " + file);
        return (Map<String, Object>) doc;
    }

    private static Map<String, Object> podSpec(final String fileName) throws IOException {
        Map<String, Object> deployment = findDoc(fileName, "Deployment");
        Map<String, Object> spec = asMap(deployment.get("spec"));
        Map<String, Object> template = asMap(spec.get("template"));
        return asMap(template.get("spec"));
    }

    private static Map<String, Object> firstContainer(final String fileName) throws IOException {
        List<Object> containers = asList(podSpec(fileName).get("containers"));
        return asMap(containers.get(0));
    }

    private static String probePath(final Map<String, Object> container, final String probeName) {
        Map<String, Object> probe = asMap(container.get(probeName));
        assertNotNull(probe, probeName + " 未配置");
        return String.valueOf(asMap(probe.get("httpGet")).get("path"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(final Object value) {
        assertNotNull(value, "期望一个映射，实际为 null");
        assertTrue(value instanceof Map, "期望一个映射，实际为 " + value.getClass());
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(final Object value) {
        assertNotNull(value, "期望一个列表，实际为 null");
        assertTrue(value instanceof List, "期望一个列表，实际为 " + value.getClass());
        return (List<Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> findDocIn(final Path dir, final String fileName,
                                                 final String kind,
                                                 final String... name) throws IOException {
        for (Map<String, Object> doc : loadAllIn(dir, fileName)) {
            if (!kind.equals(doc.get("kind"))) {
                continue;
            }
            if (name.length > 0) {
                Map<String, Object> metadata = asMap(doc.get("metadata"));
                if (!name[0].equals(metadata.get("name"))) {
                    continue;
                }
            }
            return doc;
        }
        fail("未找到 kind=" + kind + " 的清单，文件: " + dir.resolve(fileName));
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> findDoc(final String fileName,
                                               final String kind,
                                               final String... name) throws IOException {
        return findDocIn(BASE, fileName, kind, name);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> loadAllIn(final Path dir, final String fileName) throws IOException {
        Path file = dir.resolve(fileName);
        assertTrue(Files.exists(file), "清单文件不存在: " + file.toAbsolutePath());
        List<Map<String, Object>> docs = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file)) {
            for (Object doc : new Yaml().loadAll(in)) {
                if (doc instanceof Map) {
                    docs.add((Map<String, Object>) doc);
                }
            }
        }
        assertTrue(!docs.isEmpty(), "清单文件为空: " + file);
        return docs;
    }

    private static List<Map<String, Object>> loadAll(final String fileName) throws IOException {
        return loadAllIn(BASE, fileName);
    }
}
