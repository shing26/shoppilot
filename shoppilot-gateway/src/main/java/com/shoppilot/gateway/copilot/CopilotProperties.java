package com.shoppilot.gateway.copilot;

import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * 坐席 Copilot 配置（AC-COPILOT-1，前缀 {@code shoppilot.copilot}）。
 *
 * <p>独立于 {@code shoppilot.agent}：agent 记录保持 4 组件不变，避免破坏既有构造与绑定；
 * 超时后降级为无草稿，不阻塞接管。
 */
@Validated
@ConfigurationProperties(prefix = "shoppilot.copilot")
public record CopilotProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("3s")
        @DurationMin(nanos = 1, message = "shoppilot.copilot.timeout must be greater than 0")
        Duration timeout) {
}
