package org.unreal.modelrouter.persistence.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FileStoreManager#saveConfigVersion} 的空表语义守护（issue #1376）。
 *
 * <p><b>缺陷史</b>：该方法曾写成 {@code if (config != null && !config.isEmpty())} ——
 * 显式清空（空 Map）不产生版本文件，「清空配置」这个意图无处表达；
 * 与 {@code JpaStoreManagerTest.EMPTY-004} 同族（那边的早退是
 * {@code if (config == null || config.isEmpty()) return; }）。
 *
 * <p><b>口径</b>：空 Map 是合法状态（显式清空），序列化为 {@code {}} 落版本文件；
 * 只有 {@code null} 才视为「无配置」跳过。
 */
@DisplayName("FileStoreManager 版本保存的空表语义（issue #1376）")
class FileStoreManagerVersionWriteTest {

    private static final String KEY = "model-router-config";

    @TempDir
    Path tempDir;

    private FileStoreManager storeManager;

    @BeforeEach
    void setUp() {
        storeManager = new FileStoreManager(tempDir.toString());
    }

    @Test
    @DisplayName("FVER-001: 显式清空（空 Map）必须落版本文件 {}，不得早退")
    void emptyMapVersionIsWritten() throws Exception {
        storeManager.saveConfigVersion(KEY, new HashMap<>(), 2);

        Path versionFile = tempDir.resolve(KEY + "@2.json");
        assertTrue(Files.exists(versionFile),
                "空 Map 也必须写版本文件：早退会让「显式清空」不产生版本、其它副本收不到");
        String content = Files.readString(versionFile).trim();
        assertEquals("{}", content, "空 Map 应序列化为 {} 落库");
    }

    @Test
    @DisplayName("FVER-002: null 配置不写版本文件（与空 Map 区分开）")
    void nullVersionIsNotWritten() {
        storeManager.saveConfigVersion(KEY, null, 3);

        assertFalse(Files.exists(tempDir.resolve(KEY + "@3.json")),
                "null 配置视为无配置，不应产生版本文件");
    }
}
