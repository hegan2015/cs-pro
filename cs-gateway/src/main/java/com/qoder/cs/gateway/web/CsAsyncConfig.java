package com.qoder.cs.gateway.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Path;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * LLM 请求线程隔离：消息应答走 MVC 异步 + 专用有界线程池，
 * 慢 LLM 调用不占用 Tomcat 请求线程（健康检查/SSE/页面不受拖累）；池满快速拒绝 503。
 * 池参数可配（cs.chat.async-*）：LLM 为 I/O 等待型，适当放大线程数提升慢调用并发。
 */
@Configuration
public class CsAsyncConfig implements WebMvcConfigurer {

    @Value("${cs.uploads.dir:./data/uploads}")
    private String uploadsDir;

    @Value("${cs.chat.async-core:16}")
    private int asyncCore;

    @Value("${cs.chat.async-max:64}")
    private int asyncMax;

    @Value("${cs.chat.async-queue:200}")
    private int asyncQueue;

    @Value("${cs.chat.async-timeout-ms:120000}")
    private long asyncTimeoutMs;

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/uploads/**")
                .addResourceLocations("file:" + Path.of(uploadsDir).toAbsolutePath().normalize() + "/");
    }

    @Bean
    public ThreadPoolTaskExecutor llmRequestExecutor() {
        ThreadPoolTaskExecutor ex = new ThreadPoolTaskExecutor();
        ex.setCorePoolSize(Math.max(1, asyncCore));
        ex.setMaxPoolSize(Math.max(asyncCore, asyncMax));
        ex.setQueueCapacity(Math.max(0, asyncQueue));
        ex.setThreadNamePrefix("cs-llm-req-");
        ex.setDaemon(true);
        ex.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        ex.initialize();
        return ex;
    }

    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        configurer.setTaskExecutor(llmRequestExecutor());
        configurer.setDefaultTimeout(asyncTimeoutMs);
    }
}
