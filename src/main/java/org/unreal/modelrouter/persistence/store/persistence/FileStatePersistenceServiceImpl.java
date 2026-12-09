package org.unreal.modelrouter.persistence.store.persistence;

import tools.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.common.util.JacksonHelper;
import org.unreal.modelrouter.common.util.PathSanitizer;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.StreamSupport;

/**
 * 文件存储状态持久化实现
 * 
 * Tier 3: 兜底方案，极端情况下使用文件存储
 * 当 H2 数据库故障时，使用文件存储作为最终兜底
 * 
 * @author JAiRouter Team
 * @since 2.4.4
 */
@Service
@ConditionalOnProperty(name = "jairouter.persistence.file.enabled", havingValue = "true", matchIfMissing = true)
public class FileStatePersistenceServiceImpl implements StatePersistenceService {

    private static final Logger logger = LoggerFactory.getLogger(FileStatePersistenceServiceImpl.class);
    private static final int TIER_PRIORITY = 3;

    @Value("${jairouter.persistence.file.path:./data/state}")
    private String storagePath;

    @Override
    public Mono<Boolean> save(final StateType stateType, final String key, final Map<String, Object> stateData) {
        return Mono.fromCallable(() -> {
            try {
                Path filePath = resolveFilePath(stateType, key);
                Files.createDirectories(filePath.getParent());

                // #1662: 原子替换 —— 先写同目录临时文件再 ATOMIC_MOVE。
                // 直接 writeValue(目标文件) 会在序列化中途失败/进程崩溃时留下截断的 JSON，
                // 而读取侧又把损坏内容当空状态，等于静默丢状态（见 load 注释）。
                Path tempPath = Files.createTempFile(filePath.getParent(),
                        filePath.getFileName().toString(), ".tmp");
                try {
                    JacksonHelper.getObjectMapper().writeValue(tempPath.toFile(), stateData);
                    try {
                        Files.move(tempPath, filePath, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException atomicUnsupported) {
                        // 某些文件系统（如部分网络盘）不支持原子移动，退化为覆盖移动，
                        // 至少保证「写完整才替换」这一层语义。
                        Files.move(tempPath, filePath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(tempPath);
                }
                logger.debug("State saved to file: {}", filePath);
                return true;
            } catch (IOException e) {
                logger.error("Failed to save state to file: {} for type {}", key, stateType, e);
                return false;
            }
        });
    }

    @Override
    public Mono<Map<String, Object>> load(final StateType stateType, final String key) {
        return Mono.fromCallable(() -> {
            try {
                Path filePath = resolveFilePath(stateType, key);
                if (!Files.exists(filePath)) {
                    logger.debug("No state file found for key: {}", key);
                    return new HashMap<>();
                }
                
                Map<String, Object> stateData = JacksonHelper.getObjectMapper().readValue(
                        filePath.toFile(), new TypeReference<Map<String, Object>>() { });
                logger.debug("State loaded from file: {}", filePath);
                return stateData;
            } catch (RuntimeException e) {
                // #1662: 文件存在但内容损坏时不能返回空 Map —— 空 Map 会被组合层当作
                // 「本层没有数据」继续向下查找，最终让熔断/负载均衡状态在无人察觉的情况下重置。
                // 这里抛错，由组合层 onErrorResume 降级到下一层并留 WARN。
                logger.error("State file is corrupted or unreadable: {} for type {}", key, stateType, e);
                throw new IllegalStateException("状态文件损坏: " + stateType + "/" + key, e);
            }
        });
    }

    @Override
    public Mono<Boolean> delete(final StateType stateType, final String key) {
        return Mono.fromCallable(() -> {
            try {
                Path filePath = resolveFilePath(stateType, key);
                if (Files.exists(filePath)) {
                    Files.delete(filePath);
                    logger.debug("State file deleted: {}", filePath);
                }
                return true;
            } catch (IOException e) {
                logger.error("Failed to delete state file: {} for type {}", key, stateType, e);
                return false;
            }
        });
    }

    @Override
    public Mono<Boolean> exists(final StateType stateType, final String key) {
        return Mono.fromCallable(() -> {
            Path filePath = resolveFilePath(stateType, key);
            return Files.exists(filePath);
        });
    }

    @Override
    public Mono<Iterable<String>> getAllKeys(final StateType stateType) {
        return Mono.fromCallable(() -> {
            Path dirPath = resolveDirectoryPath(stateType);
            if (!Files.exists(dirPath)) {
                return new HashMap<String, String>().keySet();
            }
            
            return StreamSupport.stream(Files.list(dirPath).spliterator(), false)
                    .filter(p -> p.toString().endsWith(".json"))
                    .map(p -> p.getFileName().toString().replace(".json", ""))
                    .collect(java.util.stream.Collectors.toList());
        });
    }

    @Override
    public Mono<Integer> saveBatch(final StateType stateType, final Map<String, Map<String, Object>> states) {
        if (states.isEmpty()) {
            return Mono.just(0);
        }

        int successCount = 0;
        for (Map.Entry<String, Map<String, Object>> entry : states.entrySet()) {
            Boolean result = save(stateType, entry.getKey(), entry.getValue()).block(org.unreal.modelrouter.common.util.ReactorTimeouts.BLOCK);
            if (Boolean.TRUE.equals(result)) {
                successCount++;
            }
        }
        return Mono.just(successCount);
    }

    @Override
    public Mono<Map<String, Map<String, Object>>> loadBatch(final StateType stateType, final Iterable<String> keys) {
        Map<String, Map<String, Object>> result = new HashMap<>();
        for (String key : keys) {
            Map<String, Object> stateData = load(stateType, key).block(org.unreal.modelrouter.common.util.ReactorTimeouts.BLOCK);
            if (stateData != null && !stateData.isEmpty()) {
                result.put(key, stateData);
            }
        }
        return Mono.just(result);
    }

    @Override
    public Mono<Boolean> clearAll(final StateType stateType) {
        return Mono.fromCallable(() -> {
            try {
                Path dirPath = resolveDirectoryPath(stateType);
                if (Files.exists(dirPath)) {
                    Files.walk(dirPath)
                            .filter(Files::isRegularFile)
                            .forEach(p -> {
                                try {
                                    Files.delete(p);
                                } catch (IOException e) {
                                    logger.warn("Failed to delete file: {}", p, e);
                                }
                            });
                    Files.deleteIfExists(dirPath);
                }
                logger.info("All state files cleared for type: {}", stateType);
                return true;
            } catch (IOException e) {
                logger.error("Failed to clear all state files for type {}", stateType, e);
                return false;
            }
        });
    }

    @Override
    public Mono<Boolean> isHealthy() {
        return Mono.fromCallable(() -> {
            try {
                Path basePath = PathSanitizer.sanitizePath(storagePath);
                Files.createDirectories(basePath);
                return Files.isDirectory(basePath) && Files.isWritable(basePath);
            } catch (Exception e) {
                logger.warn("File storage health check failed: {}", e.getMessage());
                return false;
            }
        });
    }

    @Override
    public String getTierName() {
        return "file";
    }

    @Override
    public int getTierPriority() {
        return TIER_PRIORITY;
    }

    /**
     * 解析文件存储路径（强制落在 storagePath 根内）
     */
    private Path resolveFilePath(final StateType stateType, final String key) {
        Path basePath = PathSanitizer.sanitizePath(storagePath);
        Path target = PathSanitizer.resolveUnderRoot(basePath, stateType.name().toLowerCase(), key + ".json");
        return PathSanitizer.requireWithinRoot(basePath, target);
    }

    /**
     * 解析目录路径（强制落在 storagePath 根内）
     */
    private Path resolveDirectoryPath(final StateType stateType) {
        Path basePath = PathSanitizer.sanitizePath(storagePath);
        Path target = PathSanitizer.resolveUnderRoot(basePath, stateType.name().toLowerCase());
        return PathSanitizer.requireWithinRoot(basePath, target);
    }
}