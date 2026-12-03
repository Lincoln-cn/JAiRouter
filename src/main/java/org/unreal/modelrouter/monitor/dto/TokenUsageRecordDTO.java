package org.unreal.modelrouter.monitor.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.PastOrPresent;

import java.time.LocalDateTime;

/**
 * Token 使用量记录 DTO
 * 用于记录单次 Token 使用量
 *
 * @author JAiRouter Team
 * @since 1.9.5
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public final class TokenUsageRecordDTO {

    /**
     * 追踪 ID
     */
    private String traceId;

    /**
     * 服务类型 (chat, embedding, rerank, tts, stt, imgGen 等)
     */
    private String serviceType;

    /**
     * 模型名称
     */
    private String modelName;

    /**
     * 模型提供商/适配器类型
     */
    private String provider;

    /**
     * 实例名称
     */
    private String instanceName;

    /**
     * 实例基础 URL
     */
    private String instanceUrl;

    /**
     * 输入 token 数
     */
    @Min(value = 0, message = "输入 token 数不能为负")
    private Long promptTokens;

    /**
     * 输出 token 数
     */
    @Min(value = 0, message = "输出 token 数不能为负")
    private Long completionTokens;

    /**
     * 总 token 数
     */
    @Min(value = 0, message = "总 token 数不能为负")
    private Long totalTokens;

    /**
     * API Key ID
     */
    private String apiKeyId;

    /**
     * 用户 ID
     */
    private String userId;

    /**
     * 客户端 IP
     */
    private String clientIp;

    /**
     * 是否成功
     */
    private Boolean isSuccess;

    /**
     * 错误代码
     */
    private String errorCode;

    /**
     * 错误消息
     */
    private String errorMessage;

    /**
     * 响应时间 (毫秒)
     */
    @Min(value = 0, message = "响应时间不能为负")
    private Long responseTimeMs;

    /**
     * 请求时间
     */
    @PastOrPresent(message = "请求时间不能晚于当前时间")
    private LocalDateTime occurredAt;

    /**
     * token 用量是否为估算值（#1386）。
     *
     * <p>后端未提供 usage 时网关按文本估算（中文 2 字/token、英文 4 字/token），
     * 此时为 {@code true}；上游实报 usage 时为 {@code false}。{@code null} 按 {@code false}
     * 处理（历史调用方没有该字段）。</p>
     */
    private Boolean estimated;

    /**
     * 元数据
     */
    private String metadata;
}
