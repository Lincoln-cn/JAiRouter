package org.unreal.modelrouter.router.adapter.retry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import org.unreal.modelrouter.router.adapter.UpstreamResponseFormatException;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.time.Duration;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 重试策略
 *
 * 负责定义和管理重试策略，支持指数退避和最大延迟限制。
 *
 * @author JAiRouter Team
 * @since v2.3.0
 */
@Component
public class RetryPolicy {

    private static final Logger logger = LoggerFactory.getLogger(RetryPolicy.class);

    /**
     * 默认最大重试次数
     */
    public static final int DEFAULT_MAX_RETRIES = 3;

    /**
     * 默认初始延迟 (毫秒)
     */
    public static final long DEFAULT_INITIAL_DELAY_MS = 100;

    /**
     * 默认最大延迟 (毫秒)
     */
    public static final long DEFAULT_MAX_DELAY_MS = 5000;

    /**
     * 默认退避乘数
     */
    public static final double DEFAULT_MULTIPLIER = 2.0;

    /**
     * 最大延迟上限 (毫秒) - v2.26.5
     */
    public static final long MAX_DELAY_CAP_MS = 10000;

    private final int maxRetries;
    private final Duration initialDelay;
    private final Duration maxDelay;
    private final double multiplier;

    /**
     * 非幂等请求（chat / embeddings 等按次计费的服务）在响应读超时后是否仍换实例重试（#1277）。
     *
     * <p>默认 {@code false}：读超时意味着请求已完整写出、上游可能已经开始生成并计费，
     * 重试会造成重复计费与上游孤儿生成结果。设为 {@code true} 恢复旧行为（读超时也重试），
     * 仅建议在「已确认上游对超时请求不计费」的部署里使用。</p>
     *
     * <p>配置键：{@code jairouter.router.retry.non-idempotent-timeout}（默认 {@code false}）。</p>
     */
    private boolean nonIdempotentTimeoutRetry;

    /**
     * 构造函数 - 使用默认配置
     */
    public RetryPolicy() {
        this(DEFAULT_MAX_RETRIES,
             Duration.ofMillis(DEFAULT_INITIAL_DELAY_MS),
             Duration.ofMillis(DEFAULT_MAX_DELAY_MS),
             DEFAULT_MULTIPLIER);
    }

    /**
     * 构造函数 - 自定义配置
     *
     * @param maxRetries 最大重试次数
     * @param initialDelay 初始延迟
     * @param maxDelay 最大延迟
     * @param multiplier 退避乘数
     */
    public RetryPolicy(
            final int maxRetries, final Duration initialDelay,
            final Duration maxDelay, final double multiplier) {
        this.maxRetries = maxRetries;
        this.initialDelay = initialDelay;
        this.maxDelay = maxDelay;
        this.multiplier = multiplier;
    }

    /**
     * 设置「非幂等请求响应读超时后是否仍重试」开关（#1277）。
     *
     * <p>Spring 按 {@code jairouter.router.retry.non-idempotent-timeout}（默认 {@code false}）
     * 注入；测试可通过本方法覆盖取值。</p>
     *
     * @param nonIdempotentTimeoutRetry {@code true} 表示读超时后仍重试（可能重复计费）
     */
    @Value("${jairouter.router.retry.non-idempotent-timeout:false}")
    public void setNonIdempotentTimeoutRetry(final boolean nonIdempotentTimeoutRetry) {
        this.nonIdempotentTimeoutRetry = nonIdempotentTimeoutRetry;
    }

    /**
     * 计算下次重试延迟（指数退避）
     *
     * @param retryCount 当前重试次数（从 0 开始）
     * @return 下次重试延迟
     */
    public Duration getNextDelay(final int retryCount) {
        long delayMs = (long) (initialDelay.toMillis() * Math.pow(multiplier, retryCount));
        delayMs = Math.min(delayMs, maxDelay.toMillis());
        return Duration.ofMillis(delayMs);
    }

    /**
     * 判断是否可以重试（最大次数按服务类型取，见 {@link #getMaxRetriesByServiceType}）
     *
     * <p>#1317：修复前用的是不分服务类型的 {@code maxRetries} 字段（默认 3），
     * {@link #getMaxRetriesByServiceType} 的差异化配置只用于指标上报、从不参与判定，
     * 导致 chat/embedding/tts 等实际都重试 3 次。现在判定与上报口径一致
     * （与 {@link #isRetryableForService} 同形）。</p>
     *
     * @param retryCount 当前重试次数
     * @param error 异常
     * @param serviceType 服务类型（null 按默认 1 次）
     * @return 是否可以重试
     */
    public boolean canRetry(final int retryCount, final Throwable error, final ModelServiceRegistry.ServiceType serviceType) {
        // #1435: 上游响应体不可解析（200 + 非 JSON 正文）最多换实例重试 1 次 ——
        // 第一次失败可能是单实例被 WAF 拦，换一个实例试一次；第二次仍失败说明是
        // 全局性响应格式问题（网关错误页等），继续换实例只会放大无效流量。
        // 不改 getMaxRetriesByServiceType 的语义，此处只对本异常加特例。
        if (error instanceof UpstreamResponseFormatException && retryCount >= 1) {
            logger.debug("上游响应格式错误最多换实例重试 1 次，当前 retryCount={}，不再重试", retryCount);
            return false;
        }
        final int serviceMaxRetries = getMaxRetriesByServiceType(serviceType);
        if (retryCount >= serviceMaxRetries) {
            logger.debug("达到最大重试次数：{}/{}", retryCount, serviceMaxRetries);
            return false;
        }

        // 默认所有错误都可以重试
        return true;
    }

    /**
     * 创建带重试的 Mono
     *
     * @param operation 操作
     * @param retryCondition 重试条件
     * @param <T> 结果类型
     * @return 带重试的 Mono
     */
    public <T> Mono<T> withRetry(final Supplier<Mono<T>> operation, final Predicate<Throwable> retryCondition) {
        Retry retry = Retry.backoff(maxRetries, initialDelay)
                .maxBackoff(maxDelay)
                .filter(retryCondition);

        logger.debug("创建带重试的操作：maxRetries={}, initialDelay={}, maxDelay={}",
                maxRetries, initialDelay, maxDelay);

        return Mono.fromSupplier(operation)
                .flatMap(Mono::from)
                .retryWhen(retry);
    }

    /**
     * 创建带重试的 Mono（使用默认重试条件）
     *
     * @param operation 操作
     * @param <T> 结果类型
     * @return 带重试的 Mono
     */
    public <T> Mono<T> withRetry(final Supplier<Mono<T>> operation) {
        return withRetry(operation, this::isRetryable);
    }

    /**
     * 判断错误是否可重试
     *
     * @param error 异常
     * @return 是否可重试
     */
    public boolean isRetryable(final Throwable error) {
        // #718：4xx 是调用方问题 —— 重试只会把同一个坏请求再打给上游两次，
        // 既救不了这次调用，又把「1 次 400」放大成「3 次 400」。
        // 此前只有阻塞式 HttpClientErrorException 在不可重试名单里，Reactor 侧的
        // WebClientResponseException / ResponseStatusException 与 DownstreamServiceException(4xx)
        // 全都落到末尾的「默认重试所有错误」。
        final Integer status = statusOf(error);
        if (status != null && status >= 400 && status < 500 && status != 408) {
            logger.debug("调用方错误（{}），不重试：{}", status, status == 429
                    ? "上游要求退避，重试会立刻再打一次" : error.getMessage());
            return false;
        }

        // 可重试的错误类型：超时 / 建连失败 / 下游 5xx 侧异常
        if (error instanceof java.util.concurrent.TimeoutException
            || error instanceof java.net.ConnectException
            || error instanceof java.net.SocketTimeoutException
            || error instanceof org.unreal.modelrouter.common.exception.DownstreamServiceException) {
            logger.debug("可重试错误：{}", error.getClass().getSimpleName());
            return true;
        }

        // 其余仍按「默认重试」处理（HTTP 状态未知的传输层异常，如 WebClientRequestException）
        logger.debug("重试错误：{}", error.getClass().getSimpleName());
        return true;
    }

    /**
     * #718：从异常里取下游 HTTP 状态码。
     *
     * <p>覆盖本仓链路上真实会出现的三类：{@code DownstreamServiceException}（适配器显式抛出）、
     * {@code WebClientResponseException}（Reactor 侧）、{@code ResponseStatusException}（状态保真转译）。
     * 取不到状态码（连接失败、TLS 失败、超时等）返回 {@code null}，由调用方按「未知 = 可重试」处理。</p>
     *
     * @param error 异常
     * @return HTTP 状态码；无法判定时为 {@code null}
     */
    private static Integer statusOf(final Throwable error) {
        if (error instanceof org.unreal.modelrouter.common.exception.DownstreamServiceException downstreamError) {
            return downstreamError.getStatusCode() == null ? null : downstreamError.getStatusCode().value();
        }
        if (error instanceof org.springframework.web.reactive.function.client.WebClientResponseException
                webClientError) {
            return webClientError.getStatusCode().value();
        }
        if (error instanceof org.springframework.web.server.ResponseStatusException statusError) {
            return statusError.getStatusCode().value();
        }
        if (error instanceof org.springframework.web.client.HttpClientErrorException clientError) {
            return clientError.getStatusCode().value();
        }
        return null;
    }

    /**
     * #827 / #1277：按「失败发生的阶段」判断是否重试 —— 请求没写出去才安全，写出去之后重试可能重复计费。
     *
     * <p>#827：TTS / STT / 生图 / 图像编辑的请求不可重复下发：上游可能已经生成内容并计费，
     * 只是响应没回到网关。对这类服务重试 5xx 或读超时，会把「1 次失败」放大成
     * 「2 次计费」，用户拿到的是其中一次的结果，另一次白付钱。</p>
     *
     * <p>#1277：chat / embeddings 虽然「重复下发」对响应语义幂等，但上游按次计费 ——
     * 响应读超时意味着请求已完整写出、上游可能已开始生成并计费，换实例重发同样会重复计费。
     * 因此这两类只在「请求根本没发出去」时重试（与媒体类同口径），除非显式设置
     * {@code jairouter.router.retry.non-idempotent-timeout=true} 恢复旧行为。</p>
     *
     * <p>唯一安全的例外是「连接建立失败」——请求连上游的 TCP 连接都没建起来，
     * 可以确定上游没有收到请求（见 {@link #neverReachedUpstream(Throwable)}）。</p>
     *
     * @param error       异常
     * @param serviceType 服务类型
     * @return 是否允许重试
     */
    public boolean isRetryableForService(final Throwable error,
            final ModelServiceRegistry.ServiceType serviceType) {
        // #1435: 上游响应体不可解析（200 + 非 JSON 正文，如 WAF 拦截页）——
        // 允许换实例重试（首次失败可能只是单实例被拦），次数上限由 canRetry 的
        // 特例限制为最多 1 次。放在 isRetryable 之前：媒体类服务的
        // isNonIdempotent 分支不得否决这次换实例（响应是 200，无重复下发风险）。
        if (error instanceof UpstreamResponseFormatException) {
            return true;
        }
        if (!isRetryable(error)) {
            return false;
        }
        // 阶段判定：建连失败 = 请求从未写出，对任何服务都可安全重试
        if (neverReachedUpstream(error)) {
            logger.debug("建连失败（请求未写出），可安全重试：{}", error.getClass().getSimpleName());
            return true;
        }
        // 走到这里 = 请求可能已完整写出、上游可能已经开始处理
        if (isNonIdempotent(serviceType)) {
            logger.warn("媒体类服务（{}）不重试非建连失败，避免重复下发与重复计费：{}",
                    serviceType, error.getClass().getSimpleName());
            return false;
        }
        // #1277：chat / embeddings 的响应读超时 = 请求已写出且上游可能已生成并计费
        if (isPerRequestBilled(serviceType) && isResponseReadTimeout(error)) {
            if (nonIdempotentTimeoutRetry) {
                logger.warn("[可能重复计费] {} 响应读超时后按 jairouter.router.retry.non-idempotent-timeout=true 重试，"
                                + "上游可能已对前一次请求生成并计费：{}",
                        serviceType, error.getClass().getSimpleName());
                return true;
            }
            logger.warn("[可能重复计费] {} 响应读超时，请求已写出且上游可能已生成并计费，"
                            + "不重试以避免重复计费（如需恢复旧行为请设置 jairouter.router.retry.non-idempotent-timeout=true）：{}",
                    serviceType, error.getClass().getSimpleName());
            return false;
        }
        return true;
    }

    /**
     * 该服务类型的请求是否不幂等（重复下发会产生副作用）。
     *
     * @param serviceType 服务类型
     * @return true 表示不幂等
     */
    static boolean isNonIdempotent(final ModelServiceRegistry.ServiceType serviceType) {
        return serviceType == ModelServiceRegistry.ServiceType.tts
                || serviceType == ModelServiceRegistry.ServiceType.stt
                || serviceType == ModelServiceRegistry.ServiceType.imgGen
                || serviceType == ModelServiceRegistry.ServiceType.imgEdit;
    }

    /**
     * 该服务类型是否按请求计费（#1277）：同一逻辑请求重复下发会被上游重复计费。
     *
     * <p>chat / embeddings 的「重复请求」对响应语义幂等（同样的输入产出同样的输出），
     * 但上游对每次请求独立计费，超时后换实例重发会把 1 次计费放大成 N 次。
     * rerank 同为按次计费的 POST，但不在 #1277 的处置范围内，暂保持原行为。</p>
     *
     * @param serviceType 服务类型
     * @return true 表示重复下发会重复计费
     */
    static boolean isPerRequestBilled(final ModelServiceRegistry.ServiceType serviceType) {
        return serviceType == ModelServiceRegistry.ServiceType.chat
                || serviceType == ModelServiceRegistry.ServiceType.embedding;
    }

    /**
     * 请求是否死于「响应读超时」（#1277）：请求已完整写出，上游可能已经开始生成并计费。
     *
     * <p>沿 cause 链找（与 {@link #neverReachedUpstream(Throwable)} 同为深度 8），
     * 因为 Reactor Netty 的读超时（{@code io.netty.handler.timeout.ReadTimeoutException}）
     * 会被 Spring 包进 {@code WebClientRequestException} 才到达判定处。同时认 JDK 的
     * {@link java.util.concurrent.TimeoutException} / {@link java.net.SocketTimeoutException}
     * 与 Netty 的 {@code io.netty.handler.timeout.TimeoutException}
     * （与 {@code ErrorResponseBuilder#isUpstreamTimeout} 的口径一致）。</p>
     *
     * @param error 异常
     * @return true 表示响应读超时（请求已写出）
     */
    static boolean isResponseReadTimeout(final Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 8) {
            if (current instanceof java.util.concurrent.TimeoutException
                    || current instanceof java.net.SocketTimeoutException
                    || current instanceof io.netty.handler.timeout.TimeoutException) {
                return true;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }

    /**
     * 请求是否根本没到达上游：连接被拒 / 域名解析失败 / 无路由。
     *
     * <p>沿着 cause 链找，因为 Reactor 侧会把真实原因包在
     * {@code WebClientRequestException} 或 {@code RetryExhaustedException} 里面。
     * 读超时（{@code SocketTimeoutException} / {@code TimeoutException}）<b>不</b>属于这一类：
     * 请求已经发出去了，上游可能已经处理完。</p>
     *
     * @param error 异常
     * @return true 表示可以确定上游没有收到请求
     */
    static boolean neverReachedUpstream(final Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 8) {
            if (current instanceof java.net.ConnectException
                    || current instanceof java.net.UnknownHostException
                    || current instanceof java.net.NoRouteToHostException) {
                return true;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }

    /**
     * 获取最大重试次数
     */
    public int getMaxRetries() {
        return maxRetries;
    }

    /**
     * 获取初始延迟
     */
    public Duration getInitialDelay() {
        return initialDelay;
    }

    /**
     * 获取最大延迟
     */
    public Duration getMaxDelay() {
        return maxDelay;
    }

    /**
     * 获取退避乘数
     */
    public double getMultiplier() {
        return multiplier;
    }

    // ============ v2.26.5: 从 BaseAdapter 迁移的方法 ============

    /**
     * 根据服务类型获取最大重试次数
     *
     * @param serviceType 服务类型
     * @return 最大重试次数
     */
    public int getMaxRetriesByServiceType(final ModelServiceRegistry.ServiceType serviceType) {
        if (serviceType == null) {
            return 1;
        }
        switch (serviceType) {
            case chat:
                return 2; // 聊天服务重试2次
            case embedding:
                return 2; // 嵌入服务重试2次
            case rerank:
                return 1; // 重排序服务重试1次（避免body重读问题）
            case tts:
                return 1; // TTS服务重试1次（文件较大）
            case stt:
                return 1; // STT服务重试1次（文件较大）
            case imgGen:
                return 1; // 图像生成重试1次（耗时较长）
            case imgEdit:
                return 1; // 图像编辑重试1次（耗时较长）
            default:
                return 1; // 默认重试1次
        }
    }

    /**
     * 计算重试延迟（指数退避）
     *
     * @param retryCount 当前重试次数
     * @return 延迟毫秒数
     */
    public long calculateRetryDelay(final int retryCount) {
        // 指数退避：基础延迟 * 2^重试次数，最大不超过10秒
        long baseDelay = 1000; // 1秒基础延迟
        long delay = baseDelay * (long) Math.pow(2, retryCount);
        return Math.min(delay, MAX_DELAY_CAP_MS);
    }
}
