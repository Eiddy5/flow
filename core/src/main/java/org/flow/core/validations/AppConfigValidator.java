package org.flow.core.validations;

import java.io.Serial;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.util.List;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.env.Environment;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

/**
 * 应用启动配置校验器，用于在容器初始化阶段检查关键配置项的合法性。
 */
@Slf4j
@Context
public class AppConfigValidator {
    private static final String FLOW_URL_KEY = "flow.url";

    private Environment environment;

    /**
     * 使用 Micronaut 环境配置构造应用配置校验器。
     *
     * @param environment 当前应用运行的配置环境，不能为 {@code null}
     */
    @Inject
    public AppConfigValidator(Environment environment) {
        this.environment = environment;
    }

    /**
     * 在容器启动完成后执行配置校验；若存在任意非法配置项则记录错误日志并抛出 {@link AppConfigException}。
     *
     * @throws AppConfigException 当存在至少一项配置校验失败时抛出
     */
    @PostConstruct
    void validate() {
        List<ConfigValidationResult> results = validateConfiguration(environment);

        results.stream()
            .filter(result -> !result.valid())
            .forEach(result -> log.error(result.message()));

        if (results.stream().anyMatch(result -> !result.valid())) {
            throw new AppConfigException("Invalid configuration");
        }
    }

    /**
     * 对应用级配置执行无副作用校验并返回每项配置检查的结果列表。
     *
     * @param environment 待校验的配置环境，不能为 {@code null}
     * @return 每项配置检查结果组成的不可变列表，永不为 {@code null}
     */
    public static List<ConfigValidationResult> validateConfiguration(Environment environment) {
        return List.of(
            validateFlowUrl(environment)
        );
    }

    /**
     * 校验 {@code flow.url} 配置项是否为合法的 HTTP 或 HTTPS 地址；未配置该键时直接通过。
     *
     * @param environment 待校验的配置环境，不能为 {@code null}
     * @return {@code flow.url} 的校验结果
     */
    private static ConfigValidationResult validateFlowUrl(Environment environment) {
        if (!environment.containsProperty(FLOW_URL_KEY)) {
            return ConfigValidationResult.valid(FLOW_URL_KEY);
        }
        String rawUrl = environment.getProperty(FLOW_URL_KEY, String.class).orElseThrow();
        URL url;

        try {
            url = URI.create(rawUrl).toURL();
        } catch (IllegalArgumentException | MalformedURLException e) {
            return ConfigValidationResult.invalid(
                FLOW_URL_KEY,
                "Value of the '" + FLOW_URL_KEY + "' configuration property must be a valid URL - e.g. https://your.company.com"
            );
        }

        if (!List.of("http", "https").contains(url.getProtocol())) {
            return ConfigValidationResult.invalid(
                FLOW_URL_KEY,
                "Value of the '" + FLOW_URL_KEY + "' configuration property must contain either HTTP or HTTPS scheme - e.g. https://your.company.com"
            );
        }

        return ConfigValidationResult.valid(FLOW_URL_KEY);
    }

    /**
     * 应用配置非法异常。
     */
    public static class AppConfigException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * 使用错误消息构造配置异常实例。
         *
         * @param errorMessage 描述配置错误原因的文本
         */
        public AppConfigException(String errorMessage) {
            super(errorMessage);
        }
    }
}
