package org.unreal.modelrouter.persistence.migration;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 已发布迁移脚本的不可变性守卫（本次事故驱动）。
 *
 * <p>背景：v3.9.3 发布后，工作树里一份「把 V20 回退到旧内容」的遗留改动被误带进
 * 无关提交（#1669），使 master 上的 V20 与已发布 tag 不一致。Flyway 会对已应用的
 * 迁移做校验和比对，这种「已发布脚本内容被改」会让所有老库升级时直接报
 * {@code Migration checksum mismatch} 起不来。
 *
 * <p>本测试固定 v3.9.3 中 V20（h2/postgres 两份）的规范化内容哈希：
 * 行尾统一为 LF、去掉末尾空行后再算 SHA-256。只要有人再动这两个已发布文件，
 * 测试立即变红；如果确实需要改 schema，必须新增迁移脚本，而不是改历史文件。
 */
class PublishedMigrationImmutabilityTest {

    /** v3.9.3 发布时的 V20 内容（LF 规范化后）。 */
    private static final String V20_H2_SHA256 =
            "c198853c350ef69c2cfbea7b965316a344d036d5c248feb447eecdca6411da83";
    private static final String V20_POSTGRES_SHA256 =
            "24eaa4b09c840498f806268fc96eec015415ee497e4adc9ba24272b96cc1192a";

    @Test
    @DisplayName("V20（h2）保持 v3.9.3 发布时的内容")
    void h2V20IsFrozen() throws Exception {
        assertEquals(V20_H2_SHA256, sha256Of("db/migration/h2/V20__sla_credential_policy.sql"),
                "V20 在 v3.9.3 已发布，改它会破坏老库升级的 Flyway 校验和；如需变更请新增迁移");
    }

    @Test
    @DisplayName("V20（postgres）保持 v3.9.3 发布时的内容")
    void postgresV20IsFrozen() throws Exception {
        assertEquals(V20_POSTGRES_SHA256,
                sha256Of("db/migration/postgres/V20__sla_credential_policy.sql"),
                "V20 在 v3.9.3 已发布，改它会破坏老库升级的 Flyway 校验和；如需变更请新增迁移");
    }

    private static String sha256Of(final String classpathResource) throws IOException, NoSuchAlgorithmException {
        try (InputStream in = PublishedMigrationImmutabilityTest.class.getClassLoader()
                .getResourceAsStream(classpathResource)) {
            assertNotNull(in, "找不到迁移脚本: " + classpathResource);
            final byte[] bytes = in.readAllBytes();
            final String normalized = new String(bytes, StandardCharsets.UTF_8)
                    .replace("\r\n", "\n")
                    .replaceAll("\n+$", "");
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(normalized.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
