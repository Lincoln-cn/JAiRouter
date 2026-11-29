package org.unreal.modelrouter.config.core;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.web.reactive.config.WebFluxConfigurer;

/**
 * WebFlux Multipart 配置
 * 确保multipart请求能够正确处理
 * 兼容各个Spring版本的简化配置
 */
@Configuration
public class WebFluxMultipartConfig implements WebFluxConfigurer {

    @Override
    public void configureHttpMessageCodecs(final ServerCodecConfigurer configurer) {
        // 配置内存缓冲区大小 - 这是最重要的配置
        configurer.defaultCodecs().maxInMemorySize(10 * 1024 * 1024); // 10MB

        // #1263：这里原本无条件 enableLoggingRequestDetails(true)，注释却写着「生产环境建议关闭」。
        // 一旦有人把 org.springframework.web 调到 DEBUG（排障常用），Authorization 头与完整请求体
        // 就会被写进日志。改为不覆盖 Spring 的默认值（false），需要时用标准属性开启：
        //   spring.codec.log-request-details=true
    }
}