package org.unreal.modelrouter.auth.security.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.util.ApiKeyFormat;
import org.unreal.modelrouter.auth.security.util.SecretKeyValidator;
import org.unreal.modelrouter.auth.security.util.SecretKeyValidator.ValidationResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 启动时密钥安全检查器
 * 在应用启动时验证 JWT 密钥和密码的强度
 *
 * 启用条件：
 * - jairouter.security.startup-check.enabled=true（默认启用）
 * - 生产环境自动启用
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "jairouter.security.startup-check.enabled", havingValue = "true", matchIfMissing = true)
public class StartupSecretKeyChecker implements CommandLineRunner {

    /**
     * 生产类环境下显式允许「配置预置的弱 API Key」继续启动的逃生开关（#1570）。
     *
     * <p>只放行本项检查；JWT 密钥与管理员口令仍然按 {@link StartupSecurityGate} 判定。</p>
     */
    private static final String ALLOW_WEAK_API_KEYS_ENV = "JAIRouter_ALLOW_WEAK_CONFIGURED_API_KEYS";


    /**
     * 已移除的兼容变量名（#674）。这些名字在配置绑定里从来就不生效或已不再绑定，
     * 现在只用于启动时提醒运维「别再设它」。
     */
    static final List<String> REMOVED_ENV_NAMES = List.of(
            "DEV_JWT_SECRET",
            "STAGING_JWT_SECRET",
            "PROD_JWT_SECRET",
            "ADMIN_PASSWORD");

    /**
     * 从一组环境变量名里挑出仍在使用「已移除的兼容名字」的那些。
     *
     * <p>抽成纯函数是为了可单测：{@code System.getenv()} 在测试里不可控。</p>
     *
     * @param envNames 环境变量名集合（生产调用处传 {@code System.getenv().keySet()}）
     * @return 命中的已移除变量名，按 {@link #REMOVED_ENV_NAMES} 的顺序；无命中则为空列表
     */
    static List<String> removedEnvNamesPresent(final java.util.Set<String> envNames) {
        if (envNames == null || envNames.isEmpty()) {
            return List.of();
        }
        return REMOVED_ENV_NAMES.stream().filter(envNames::contains).toList();
    }

    /**
     * {@code ${random.uuid}} 生成值的形态（#1247）。配置项写成 {@code ${JWT_SECRET:${random.uuid}}}
     * 时，没设环境变量就会拿到一个 UUID —— 它看起来像强密钥，但其实是「每次启动都不一样、
     * 重启即让全部令牌失效」的一次性值，不能当成「已配置」。
     */
    private static final Pattern RANDOM_GENERATED_VALUE = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    /** 与 {@code config/auth/jwt.yml} 里 {@code secret: "${JWT_SECRET:${random.uuid}}"} 对应的绑定键 */
    static final String JWT_SECRET_PROPERTY = "jairouter.security.jwt.secret";

    /**
     * 解析某个密钥类变量的「生效值」（issue #1247）。
     *
     * <p>此前这里直接读 {@code System.getenv(NAME)}，而 yaml 里的 {@code ${NAME:…}} 是由 Spring 的
     * {@code Environment} 展开的 —— 后者还包含系统属性与命令行参数（{@code -DNAME=…}、
     * {@code --NAME=…}），优先级都高于环境变量。于是「门闩检查的值」可能与「真正生效的值」是两个
     * 不同的东西：用 {@code -D} 传了强密钥，门闩仍读不到，生产环境直接拒绝启动。</p>
     *
     * <p>解析顺序与 Spring 的占位符解析保持一致：</p>
     * <ol>
     *   <li>{@code environment.getProperty(NAME)} —— 系统属性 / 命令行 / 环境变量三源合一</li>
     *   <li>{@code environment.getProperty(propertyKey)} —— 配置文件里直接写死（而非走占位符）时，
     *       真正生效的是这个属性；值为 {@code ${random.uuid}} 的产物时不算「已配置」</li>
     *   <li>{@code System.getenv(NAME)} —— {@code Environment} 不可用时的兜底</li>
     * </ol>
     *
     * @param environment Spring 环境；为 {@code null} 时退化为只读环境变量
     * @param envName     变量名，如 {@code JWT_SECRET}
     * @param propertyKey 可能被直接写死的配置键；没有这类键时传 {@code null}
     * @return 生效值；三处都没有则返回 {@code null}
     */
    public static String resolveConfiguredValue(final Environment environment, final String envName,
                                                final String propertyKey) {
        if (environment != null) {
            final String fromEnvironment = environment.getProperty(envName);
            if (fromEnvironment != null && !fromEnvironment.isBlank()) {
                return fromEnvironment.trim();
            }
            if (propertyKey != null) {
                final String configured = environment.getProperty(propertyKey);
                if (configured != null && !configured.isBlank() && !isRandomGenerated(configured)) {
                    return configured.trim();
                }
            }
        }
        final String fromSystemEnv = System.getenv(envName);
        return (fromSystemEnv == null || fromSystemEnv.isBlank()) ? null : fromSystemEnv.trim();
    }

    private static boolean isRandomGenerated(final String value) {
        return RANDOM_GENERATED_VALUE.matcher(value.trim()).matches();
    }

    private static final String ASCII_ART_BORDER = "\n"
            + "╔══════════════════════════════════════════════════════════════════════════════╗\n"
            + "║                                                                              ║\n"
            + "║                            JAiRouter 安全密钥检查                             ║\n"
            + "║                                                                              ║\n"
            + "╚══════════════════════════════════════════════════════════════════════════════╝\n";

    @Autowired
    private Environment environment;

    @Autowired
    private SecurityProperties securityProperties;

    @Override
    public void run(final String... args) throws Exception {
        log.info(ASCII_ART_BORDER);

        boolean allPassed = true;
        boolean isProduction = isProductionEnvironment();

        // 生产环境检查 JWT 是否启用
        allPassed &= checkJwtEnabledForProduction(isProduction);

        // 检查 JWT 密钥
        allPassed &= checkJwtSecrets();

        // 检查管理员密码
        allPassed &= checkAdminPassword();

        // #1459：配置里预置的 API Key 若为弱口令或公开示例值，生产环境同样不放行
        allPassed &= checkConfiguredApiKeys(isProduction);

        // [P0] legacy profile 不得静默关闭认证：application-legacy.yml 把
        // jairouter.security.enabled 设为 false，SecurityConfiguration 整条不装配，
        // 管理面（含 API Key 列表）对任何能访问端口的人匿名可读。这里只拦 legacy：
        // 显式选择 legacy 的部署必须再显式设置逃生舱，才允许裸奔。
        allPassed &= checkSecurityEnabledForLegacyProfile();

        // #674：已移除的兼容变量名不再生效，必须明确告知，否则运维会以为设置成功
        warnRemovedEnvNames();

        // #802：管理员口令的打印已移到 JpaDatabaseInitializer#initializeJwtAccounts ——
        // 只有它知道「这次是否真的把账号写进了库」。留在这里会误导：库已有账号时，
        // 本次 YAML 里的随机口令并不会生效（AccountManager 库内优先），打印出来必然登不进。

        if (!allPassed) {
            log.error("\n"
                + "╔══════════════════════════════════════════════════════════════════════════════╗\n"
                + "║  ⚠️  安全警告：检测到弱密钥或弱密码                                          ║\n"
                + "║                                                                              ║\n"
                + "║  在生产环境使用之前，请务必：                                                ║\n"
                + "║  1. 设置强密钥：export JWT_SECRET=\"<随机生成的 32+ 字节密钥>\"                    ║\n"
                + "║  2. 设置强密码：export INITIAL_ADMIN_PASSWORD=\"<复杂密码>\"                     ║\n"
                + "║  3. 启用 JWT 认证：jairouter.security.jwt.enabled=true                       ║\n"
                + "║  4. 使用密钥生成工具：java -jar jairouter.jar --generate-key                 ║\n"
                + "║                                                                              ║\n"
                + "║  密钥生成工具使用说明：                                                      ║\n"
                + "║  --generate-key              生成 Base64 编码的 JWT 密钥                          ║\n"
                + "║  --generate-api-token        生成 API Token                                  ║\n"
                + "║  --generate-password         生成随机密码                                    ║\n"
                + "╚══════════════════════════════════════════════════════════════════════════════╝\n");
        } else {
            log.info("\n"
                + "╔══════════════════════════════════════════════════════════════════════════════╗\n"
                + "║  ✓ 所有密钥和密码检查通过                                                    ║\n"
                + "╚══════════════════════════════════════════════════════════════════════════════╝\n");
        }

        // R4-P1：生产 fail-fast — 检查失败不得带着默认密钥/弱配置继续启动
        // #1529：逃生舱与环境值走同一个取值来源（系统属性/命令行参数也生效），
        // 否则「按提示设置了 -DJAIRouter_SKIP_AUTH_WARNING=true」仍会被判失败。
        StartupSecurityGate.enforce(isProduction, allPassed,
                resolveConfiguredValue(environment, StartupSecurityGate.SKIP_ENV, null));
    }


    /**
     * 提醒仍然设置着已移除兼容变量名的部署（#674）。
     *
     * <p>只 warn 不拦截：这些名字现在一律不生效，若因此缺了真正需要的变量，
     * 会在上面的密钥/口令检查或配置绑定阶段以更具体的原因失败。</p>
     */
    private void warnRemovedEnvNames() {
        final List<String> present = removedEnvNamesPresent(System.getenv().keySet());
        if (present.isEmpty()) {
            return;
        }
        log.warn("⚠️  以下环境变量已不再生效（#674）：{}", present);
        log.warn("    JWT 密钥请用 JWT_SECRET，管理员口令请用 INITIAL_ADMIN_PASSWORD；"
                + "别名不再被读取，删掉它们以免误判。");
    }


    /**
     * legacy profile 关闭认证时必须显式使用逃生舱（[P0] 管理面匿名回归防线）。
     *
     * <p>只针对 {@code legacy}：dev/test 等环境关安全是既有用法，不在此拦截。
     * 拦截方式复用 {@link StartupSecurityGate} 的逃生舱（{@code JAIRouter_SKIP_AUTH_WARNING=true}），
     * 因此不会引入第二套开关。</p>
     *
     * @return 通过为 true；legacy 下关闭认证且未设逃生舱为 false（由 enforce 在生产 fail-fast；
     *         非生产则只打 ERROR 日志，与现有「非生产仅告警」口径一致）
     */
    private boolean checkSecurityEnabledForLegacyProfile() {
        final boolean legacy = Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> "legacy".equalsIgnoreCase(profile));
        if (!legacy) {
            return true;
        }
        final boolean securityEnabled = Boolean.parseBoolean(
                resolveConfiguredValue(environment, "jairouter.security.enabled", "true"));
        if (securityEnabled) {
            return true;
        }
        final boolean skip = "true".equalsIgnoreCase(
                resolveConfiguredValue(environment, StartupSecurityGate.SKIP_ENV, null));
        if (skip) {
            log.warn("legacy profile 关闭了 jairouter.security.enabled，已按 {} 显式放行；管理面处于匿名状态。",
                    StartupSecurityGate.SKIP_ENV);
            return true;
        }
        log.error(String.join("\n",
                "╔══════════════════════════════════════════════════════════════════════════════╗",
                "║  🚨 legacy profile 关闭了认证（jairouter.security.enabled=false）               ║",
                "║  这会让 /api/security/api-keys 等管理接口对任何能访问端口的人匿名可用。         ║",
                "║  处理方式：改用 application-legacy.yml 中除 security.enabled 外的兼容开关，       ║",
                "║  或显式设置 JAIRouter_SKIP_AUTH_WARNING=true 并自行承担暴露风险。              ║",
                "╚══════════════════════════════════════════════════════════════════════════════╝"));
        return false;
    }


    /**
     * 检查是否为生产类环境（prod / production / staging）.
     *
     * <p>#1452：staging 与 prod 用同一套启动门闩。它虽然叫「预发」，但对外可达、
     * 且 {@code application-staging.yml} 不提供任何默认密钥 —— 空密钥不会让它拒绝启动，
     * 而是让登录与受保护端点在运行时失败。相比之下，启动期给出明确原因更有用。</p>
     */
    private boolean isProductionEnvironment() {
        String[] activeProfiles = environment.getActiveProfiles();
        return Arrays.stream(activeProfiles)
                .anyMatch(profile -> "prod".equalsIgnoreCase(profile)
                        || "production".equalsIgnoreCase(profile)
                        || "staging".equalsIgnoreCase(profile));
    }

    /**
     * 生产环境检查 JWT 是否启用
     */
    private boolean checkJwtEnabledForProduction(final boolean isProduction) {
        if (!isProduction) {
            log.info("当前环境：开发/测试环境，跳过 JWT 启用检查");
            return true;
        }

        log.info("当前环境：生产环境，检查 JWT 认证配置...");

        boolean jwtEnabled = securityProperties.getJwt() != null
                && securityProperties.getJwt().isEnabled();

        if (!jwtEnabled) {
            log.error("\n"
                + "╔══════════════════════════════════════════════════════════════════════════════╗\n"
                + "║  🚨 严重安全警告：生产环境 JWT 认证未启用！                                   ║\n"
                + "║                                                                              ║\n"
                + "║  这意味着所有 API 端点都将没有认证保护，存在极高的安全风险！                  ║\n"
                + "║                                                                              ║\n"
                + "║  请立即采取以下措施之一：                                                    ║\n"
                + "║  1. 启用 JWT 认证：                                                          ║\n"
                + "║     export JWT_SECRET=\"<your-secret-key>\"                                   ║\n"
                + "║     在 application-prod.yml 中设置：                                         ║\n"
                + "║     jairouter.security.jwt.enabled: true                                     ║\n"
                + "║                                                                              ║\n"
                + "║  2. 或配置其他认证方式（如 API Key、OAuth2）                                 ║\n"
                + "║                                                                              ║\n"
                + "║  如果您确定要在无认证情况下运行（如内网环境），请设置：                       ║\n"
                + "║     export " + StartupSecurityGate.SKIP_ENV + "=true"
                + " ".repeat(Math.max(0, 61 - StartupSecurityGate.SKIP_ENV.length())) + "║\n"
                + "╚══════════════════════════════════════════════════════════════════════════════╝\n");

            // 检查是否设置了跳过警告的环境变量。
            // 引用同一个常量（issue #201）：此前这里另写了一个拼写 JAROUTER_SKIP_AUTH_WARNING，
            // 而失败路径读的是 StartupSecurityGate.SKIP_ENV，导致"按提示设置却不生效"。
            // #1247：同上，Environment 覆盖 -D / --NAME 两个源
            String skipWarning = resolveConfiguredValue(environment, StartupSecurityGate.SKIP_ENV, null);
            if ("true".equalsIgnoreCase(skipWarning)) {
                log.warn("已设置 {}=true，跳过认证警告", StartupSecurityGate.SKIP_ENV);
                return true;
            }
            return false;
        }

        log.info("✓ 生产环境 JWT 认证已启用");
        return true;
    }

    /**
     * 检查 JWT 密钥配置
     */
    private boolean checkJwtSecrets() {
        log.info("正在检查 JWT 密钥配置...");

        // #674：只读 JWT_SECRET。此前这里先读 DEV_JWT_SECRET 且不分 profile，
        // 而配置绑定读的是 application-{dev,staging,prod}.yml 里的 ${JWT_SECRET:…}
        // ⇒ 两个变量同时存在时，「检查的密钥」与「实际生效的密钥」不是同一个。
        // #1247：读「生效值」而不是只读环境变量 —— ${JWT_SECRET:…} 的展开走的是同一个
        // Environment（系统属性 / 命令行参数 的优先级高于环境变量），只读 getenv 会漏掉它们。
        final String jwtSecret = resolveConfiguredValue(environment, "JWT_SECRET", JWT_SECRET_PROPERTY);

        if (jwtSecret == null || jwtSecret.isEmpty()) {
            // #664：基础配置已不再回落到公开默认密钥，缺环境变量时用 ${random.uuid} 随机生成
            // ⇒ 这里的提示必须如实说明「本次启动用的是一个一次性密钥」，而不是「默认配置」。
            if (isProductionEnvironment()) {
                // #1518：生产档不会回落到随机密钥（jwt.yml 的 ${random.uuid} 被 profile 覆盖成空串）
                log.warn("⚠️  未设置 JWT_SECRET 环境变量：生产环境将拒绝启动（启动门闩）");
            } else {
                log.warn("⚠️  未设置 JWT_SECRET 环境变量：本次启动使用配置里的随机一次性 JWT 密钥"
                        + "（重启后旧令牌全部失效；仅限非生产）");
            }
            log.warn("   生产环境必须设置 JWT_SECRET 环境变量！");
            // R4-P1：生产缺密钥 → 失败
            return StartupSecurityGate.jwtSecretOk(isProductionEnvironment(), null);
        }

        // R4-P1：生产拒绝已知默认 JWT 密钥
        if (isProductionEnvironment() && StartupSecurityGate.isDefaultJwtSecret(jwtSecret)) {
            log.error("❌ JWT 密钥仍为出厂/文档默认值，生产环境禁止使用");
            return false;
        }

        ValidationResult result = SecretKeyValidator.validateJwtSecret(jwtSecret);

        switch (result.getStrengthLevel()) {
            case VERY_WEAK:
            case WEAK:
                log.error("❌ JWT 密钥强度：{} - {}", result.getStrengthLevel().getDisplayName(), result.getMessage());
                return false;
            case MEDIUM:
                log.warn("⚠️  JWT 密钥强度：{} - {}", result.getStrengthLevel().getDisplayName(), result.getMessage());
                log.warn("   建议用于生产环境前更换为更强的密钥");
                return true;  // 允许启动，但发出警告
            case STRONG:
            case VERY_STRONG:
                log.info("✓ JWT 密钥强度：{} - 通过检查", result.getStrengthLevel().getDisplayName());
                return true;
            default:
                return true;
        }
    }

    /**
     * 检查管理员密码
     */
    private boolean checkAdminPassword() {
        log.info("正在检查管理员密码配置...");

        // #674：只读 INITIAL_ADMIN_PASSWORD。ADMIN_PASSWORD 别名已移除——配置绑定
        // （config/auth/jwt.yml 的 password）从来没读过它，只设它会让门闩以为口令已设置，
        // 而实际生效的是随机生成、又不打印的值 ⇒ 控制台登不进去。
        // #1247：同上。accounts 是列表、口令还带 {noop} 前缀，本轮不做「配置文件直写」的识别，
        // 只把来源从 System.getenv 统一到 Environment（仍保留环境变量兜底）。
        final String adminPassword = resolveConfiguredValue(environment, "INITIAL_ADMIN_PASSWORD", null);

        if (adminPassword == null || adminPassword.isEmpty()) {
            // #664：非生产环境会为 admin 随机生成一次性口令（稍后由 reportGeneratedAdminPassword 打印）
            // #1643：如实说明只接受哪些来源 —— jwt.yml 的 accounts[].password 不参与本项判定。
            log.warn("⚠️  未设置 INITIAL_ADMIN_PASSWORD 环境变量"
                    + "（只接受环境变量 / -D 系统属性 / 命令行参数；配置文件里的 jwt 账户口令不参与门闩判定）"
                    + "：非生产环境将随机生成一次性口令并打印在下方日志；生产环境必须设置");
            // R4-P1：生产必须配置管理员密码
            return StartupSecurityGate.adminPasswordOk(isProductionEnvironment(), null);
        }

        // R4-P1：默认出厂密码在生产视为失败
        if (StartupSecurityGate.isDefaultAdminPassword(adminPassword)
                && isProductionEnvironment()) {
            log.error("❌ 管理员密码仍为出厂默认值，生产环境禁止使用");
            return false;
        }

        ValidationResult result = SecretKeyValidator.validatePassword(adminPassword);

        switch (result.getStrengthLevel()) {
            case VERY_WEAK:
            case WEAK:
                log.error("❌ 管理员密码强度：{} - {}", result.getStrengthLevel().getDisplayName(), result.getMessage());
                return false;
            case MEDIUM:
                log.warn("⚠️  管理员密码强度：{} - {}", result.getStrengthLevel().getDisplayName(), result.getMessage());
                return true;
            case STRONG:
            case VERY_STRONG:
                log.info("✓ 管理员密码强度：{} - 通过检查", result.getStrengthLevel().getDisplayName());
                return true;
            default:
                return true;
        }
    }

    /** API Key 去掉 {@code sk-} 前缀后的最短主体长度（#1459） */
    static final int MIN_API_KEY_BODY_LENGTH = 24;

    /**
     * 常见的弱口令 / 公开示例片段（#1459）。命中即视为「不适合出现在生产配置里」的值，
     * 与 {@code SecretKeyValidator} 只在格式上判断弱密钥不同：这里看的是「它像不像
     * 文档示例或测试凭据」。
     */
    static final List<String> WEAK_API_KEY_MARKERS = List.of(
            "test", "demo", "example", "sample", "password", "changeme",
            "secret", "123456", "default", "fake");

    /**
     * 判断一个配置里预置的 API Key 明文是否为弱口令 / 公开示例值（#1459）.
     *
     * <p>只用于「启动时提醒 / 拦截」，判据刻意保守：主体太短、命中常见示例片段、
     * 或字符种类过少（≤2 种，典型如 {@code sk-aaaa…}）都算弱。够长且随机的值一律放行。</p>
     *
     * @param raw 配置里的 API Key 明文（可为 {@code null}）
     * @return 是弱口令 / 示例值时返回 {@code true}
     */
    static boolean isWeakConfiguredApiKey(final String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String body = raw.trim();
        if (body.startsWith(ApiKeyFormat.PREFIX)) {
            body = body.substring(ApiKeyFormat.PREFIX.length());
        }
        if (body.length() < MIN_API_KEY_BODY_LENGTH) {
            return true;
        }
        final String lower = body.toLowerCase(Locale.ROOT);
        for (final String marker : WEAK_API_KEY_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return lower.chars().distinct().count() <= 2;
    }

    /**
     * 找出配置里所有弱口令 / 示例值的 API Key（#1459）.
     *
     * <p>只返回「位置 + keyId」用于日志，不返回明文：日志会进归档与工单，
     * 打印密钥本身等于把它扩散出去。只有哈希、没有明文的条目无法判断，跳过。</p>
     *
     * @param keys 配置里的 API Key 列表（可为 {@code null}）
     * @return 弱口令条目的位置描述；没有则为空列表
     */
    static List<String> weakConfiguredApiKeyLabels(final Collection<ApiKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        final List<String> labels = new ArrayList<>();
        int index = 0;
        for (final ApiKey key : keys) {
            index++;
            if (key == null || key.getKeyValue() == null || key.getKeyValue().isBlank()) {
                continue;
            }
            if (!isWeakConfiguredApiKey(key.getKeyValue())) {
                continue;
            }
            labels.add(key.getKeyId() == null || key.getKeyId().isBlank()
                    ? "第 " + index + " 个"
                    : "第 " + index + " 个（keyId=" + key.getKeyId() + "）");
        }
        return labels;
    }

    /**
     * 生产类环境是否显式允许预置弱 API Key 继续启动（#1570）。
     *
     * <p>只放行本项检查，不影响 JWT 密钥与管理员口令的门闩；默认（未设置）为拒绝。</p>
     *
     * @return 显式设置 {@code JAIRouter_ALLOW_WEAK_CONFIGURED_API_KEYS=true} 时返回 {@code true}
     */
    boolean allowWeakConfiguredApiKeys() {
        // #1643：与其余门闩取值统一走 Environment（-D / 命令行 / 环境变量三源），
        // 不再单独读 System.getenv / System.getProperty，避免「YAML 或 -D 设置却不生效」。
        final String resolved = resolveConfiguredValue(environment, ALLOW_WEAK_API_KEYS_ENV, null);
        return "true".equalsIgnoreCase(resolved);
    }

    /**
     * 检查配置里预置的 API Key 是否使用弱口令 / 公开示例值（#1459）.
     *
     * <p>生产环境命中即视为失败（随 {@link StartupSecurityGate} 一起 fail-fast）；
     * 非生产环境只 warn：开发环境用示例 Key 是常态，但要让运维看到风险。</p>
     *
     * @param isProduction 是否为生产类环境（prod / production / staging）
     * @return 通过返回 {@code true}
     */
    boolean checkConfiguredApiKeys(final boolean isProduction) {
        final SecurityProperties properties = securityProperties;
        final List<ApiKey> keys = properties == null || properties.getApiKey() == null
                ? null
                : properties.getApiKey().getKeys();
        final List<String> weak = weakConfiguredApiKeyLabels(keys);
        if (weak.isEmpty()) {
            log.info("✓ 配置中的 API Key 未发现弱口令或公开示例值（共 {} 个）", keys == null ? 0 : keys.size());
            return true;
        }
        final String detail = String.join("、", weak);
        if (isProduction) {
            if (allowWeakConfiguredApiKeys()) {
                // #1570：存量部署可能预置了示例 Key，升级即 fail-fast 会直接挡住启动。
                // 提供只作用于本项检查的逃生开关，默认仍然拒绝。
                log.error("⚠️ 配置中的 API Key 使用了弱口令或公开示例值：{}"
                        + "（已由 {} 放行；仅应在受控网络内临时使用，请尽快改用控制台生成的随机 Key）",
                        detail, ALLOW_WEAK_API_KEYS_ENV);
                return true;
            }
            log.error("❌ 配置中的 API Key 使用了弱口令或公开示例值：{}（生产环境禁止，请改用控制台生成的随机 Key）", detail);
            return false;
        }
        log.warn("⚠️  配置中的 API Key 使用了弱口令或公开示例值：{}（非生产环境放行，生产环境会拒绝启动）", detail);
        return true;
    }
}
