package org.flow.core.models.validations;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Test;

import org.flow.core.models.flows.Type;
import org.flow.core.models.flows.input.FileInput;
import org.flow.core.models.flows.quota.Quota;
import org.flow.core.models.property.Property;
import org.flow.core.models.property.PropertyValueExtractor;
import org.flow.plugin.core.flow.Sleep;

import io.micronaut.context.ApplicationContext;
import io.micronaut.core.annotation.Introspected;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.validation.validator.DefaultValidator;
import io.micronaut.validation.validator.DefaultValidatorFactory;
import io.micronaut.validation.validator.Validator;
import jakarta.inject.Inject;
import jakarta.validation.ConstraintValidatorFactory;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ParameterNameProvider;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.valueextraction.ValueExtractor;

import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest
class ValidatorIsolationTest {

    @Inject
    private ApplicationContext applicationContext;

    @Inject
    private Validator micronautValidator;

    @Inject
    private jakarta.validation.Validator jakartaValidator;

    @Inject
    private ValidatorFactory validatorFactory;

    @Inject
    private ModelValidator modelValidator;

    /**
     * 验证 Flow 核心模块未替换宿主 Micronaut 容器中的默认校验器与校验工厂，且未注册全局校验扩展 Bean。
     */
    @Test
    void shouldKeepMicronautDefaultValidatorUntouched() {
        assertThat(micronautValidator.getClass()).isEqualTo(DefaultValidator.class);
        assertThat(jakartaValidator.getClass()).isEqualTo(DefaultValidator.class);
        assertThat(validatorFactory.getClass()).isEqualTo(DefaultValidatorFactory.class);
        assertThat(modelValidator.getValidator()).isNotSameAs(jakartaValidator);

        assertThat(applicationContext.containsBean(ParameterNameProvider.class)).isFalse();
        assertThat(applicationContext.containsBean(ConstraintValidatorFactory.class)).isFalse();
        assertThat(applicationContext.containsBean(PropertyValueExtractor.class)).isFalse();
        assertThat(applicationContext.getBeansOfType(ValueExtractor.class)).isEmpty();

        Set<ConstraintViolation<HostPayload>> invalidHost = micronautValidator.validate(HostPayload.from(" "));
        assertThat(invalidHost).hasSize(1);
        assertThat(micronautValidator.validate(HostPayload.from("ok"))).isEmpty();
    }

    /**
     * 验证 Flow 内部私有校验器仍支持 {@link Property} 解包、带依赖注入的自定义校验器以及 {@code @DurationMin} 约束。
     */
    @Test
    void shouldValidateFlowModelsWithIsolatedModelValidator() {
        FileInput invalidFileInput = FileInput.builder()
            .id("file")
            .type(Type.FILE)
            .defaults(Property.ofValue(URI.create("https://example.com/a.txt")))
            .build();
        assertThat(modelValidator.isValid(invalidFileInput)).isPresent();

        FileInput validFileInput = FileInput.builder()
            .id("file")
            .type(Type.FILE)
            .defaults(Property.ofValue(URI.create("file:///tmp/a.txt")))
            .build();
        assertThat(modelValidator.isValid(validFileInput)).isEmpty();

        Quota invalidQuota = Quota.builder()
            .duration(Duration.ofSeconds(30))
            .limit(10L)
            .behavior(Quota.Behavior.FAIL)
            .build();
        assertThat(modelValidator.isValid(invalidQuota)).isPresent();

        Quota validQuota = Quota.builder()
            .duration(Duration.ofMinutes(1))
            .limit(10L)
            .behavior(Quota.Behavior.FAIL)
            .build();
        assertThat(modelValidator.isValid(validQuota)).isEmpty();

        Sleep invalidSleep = Sleep.builder()
            .id("sleep")
            .type(Sleep.class.getName())
            .duration(Property.ofValue(Duration.ZERO))
            .build();
        assertThat(modelValidator.isValid(invalidSleep)).isPresent();

        Sleep validSleep = Sleep.builder()
            .id("sleep")
            .type(Sleep.class.getName())
            .duration(Property.ofValue(Duration.ofSeconds(1)))
            .build();
        assertThat(modelValidator.isValid(validSleep)).isEmpty();
    }

    @Introspected
    record HostPayload(@NotBlank String name) {
        /**
         * 创建宿主测试负载实例。
         *
         * @param name 名称字段值，可为空白以触发校验失败
         * @return 新的 {@link HostPayload} 实例
         */
        static HostPayload from(String name) {
            return new HostPayload(name);
        }
    }
}
