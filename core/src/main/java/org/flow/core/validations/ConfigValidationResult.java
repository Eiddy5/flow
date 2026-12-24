package org.flow.core.validations;

/**
 * 单项应用配置校验结果记录，供 {@link AppConfigValidator} 在启动期或按需校验时统一返回。
 *
 * @param key 被校验的配置属性键或逻辑检查名称
 * @param valid 校验是否通过；{@code true} 表示合法，{@code false} 表示非法
 * @param message 校验失败时的错误说明；校验通过时为 {@code null}
 */
public record ConfigValidationResult(String key, boolean valid, String message) {
    /**
     * 构造配置校验结果记录。
     *
     * @param key 配置属性键
     * @param valid 是否通过校验
     * @param message 失败说明，通过时可为 {@code null}
     * @return 新的 {@link ConfigValidationResult} 实例
     */
    public static ConfigValidationResult from(String key, boolean valid, String message) {
        return new ConfigValidationResult(key, valid, message);
    }

    /**
     * 创建校验通过的结果记录。
     *
     * @param key 已通过校验的配置属性键
     * @return 标记为合法的 {@link ConfigValidationResult} 实例
     */
    public static ConfigValidationResult valid(String key) {
        return from(key, true, null);
    }

    /**
     * 创建校验失败的结果记录。
     *
     * @param key 校验失败的配置属性键
     * @param message 面向运维或开发者的错误说明
     * @return 标记为非法的 {@link ConfigValidationResult} 实例
     */
    public static ConfigValidationResult invalid(String key, String message) {
        return from(key, false, message);
    }
}
