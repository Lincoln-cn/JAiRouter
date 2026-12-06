package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

/**
 * 服务配置实体 (JPA 版本)
 * v1.5.2: 从 R2DBC 迁移到 JPA
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "service_config")
public class ServiceConfigEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "config_key", nullable = false)
    private String configKey;

    @Column(name = "service_type", nullable = false)
    private String serviceType; // chat, embedding, rerank, tts, stt, imgGen, imgEdit

    @Column(name = "adapter")
    private String adapter;

    @Column(name = "load_balance_type")
    private String loadBalanceType; // random, round-robin, least-connections, ip-hash

    /** 版本号。默认 1：新建行若留 NULL，按 is_latest 查询的读取方会看不到这一行（#1506）。 */
    @Column(name = "version")
    private Integer version = 1;

    /** 是否为最新版本。默认 false，发布新版本时由写入方显式置 true（#1506）。 */
    @Column(name = "is_latest")
    private Boolean isLatest = Boolean.FALSE;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
