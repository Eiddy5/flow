package org.flow.core.models.property;

import jakarta.validation.valueextraction.ExtractedValue;
import jakarta.validation.valueextraction.ValueExtractor;

/**
 * Flow {@link Property} 的 Jakarta Bean Validation 值提取器。
 * 仅由 {@link org.flow.core.models.validations.ModelValidator} 在内部私有校验工厂中显式注册，
 * 不作为全局 Micronaut Bean 暴露到宿主容器。
 */
public class PropertyValueExtractor implements ValueExtractor<Property<@ExtractedValue ?>> {

    /**
     * 提取 {@link Property} 中已解析的静态值并提交给校验接收器；动态表达式尚未渲染时提交 {@code null} 以跳过保存期校验。
     *
     * @param originalValue 待提取值的 {@link Property} 实例，不能为 {@code null}
     * @param receiver Jakarta Validation 值接收器，不能为 {@code null}
     */
    @Override
    public void extractValues(Property<?> originalValue, ValueReceiver receiver) {
        // this will disable validation at save time but enable it at runtime when the value would be populated
        receiver.value(null, originalValue.getValue());
    }
}
