package org.flow.core.models.validations;

import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.Set;

import org.junit.jupiter.api.Test;

import org.flow.core.models.flows.Type;
import org.flow.core.models.flows.input.FileInput;
import org.flow.core.models.flows.quota.Quota;
import org.flow.core.models.property.Property;
import org.flow.core.validations.FlowValidationService;
import org.flow.plugin.core.flow.Sleep;

import io.micronaut.context.ApplicationContext;
import io.micronaut.core.annotation.Introspected;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.validation.validator.DefaultValidator;
import io.micronaut.validation.validator.DefaultValidatorFactory;
import io.micronaut.validation.validator.Validator;
import io.micronaut.validation.validator.constraints.ConstraintValidator;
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
    private FlowValidationService flowValidationService;

    /**
     * 验证 Flow 核心模块未替换宿主 Micronaut 容器中的默认校验器与校验工厂，
     * 未注册全局校验扩展 Bean，且容器内所有 Micronaut/Jakarta {@code ConstraintValidator} Bean
     * 均不包含任何 {@code org.flow.*} 实现类。
     */
    @Test
    void shouldKeepMicronautDefaultValidatorUntouchedAndZeroFlowConstraintValidators() {
        assertThat(micronautValidator.getClass()).isEqualTo(DefaultValidator.class);
        assertThat(jakartaValidator.getClass()).isEqualTo(DefaultValidator.class);
        assertThat(validatorFactory.getClass()).isEqualTo(DefaultValidatorFactory.class);
        assertThat(flowValidationService).isNotNull();

        assertThat(applicationContext.containsBean(ParameterNameProvider.class)).isFalse();
        assertThat(applicationContext.containsBean(ConstraintValidatorFactory.class)).isFalse();
        assertThat(applicationContext.getBeansOfType(ValueExtractor.class)).isEmpty();

        Collection<ConstraintValidator> micronautConstraintValidators =
            applicationContext.getBeansOfType(ConstraintValidator.class);
        assertThat(micronautConstraintValidators)
            .noneMatch(bean -> bean.getClass().getName().startsWith("org.flow."));

        Collection<jakarta.validation.ConstraintValidator> jakartaConstraintValidators =
            applicationContext.getBeansOfType(jakarta.validation.ConstraintValidator.class);
        assertThat(jakartaConstraintValidators)
            .noneMatch(bean -> bean.getClass().getName().startsWith("org.flow."));

        Collection<BeanDefinition<ConstraintValidator>> micronautDefinitions =
            applicationContext.getBeanDefinitions(ConstraintValidator.class);
        assertThat(micronautDefinitions)
            .noneMatch(definition -> definition.getBeanType().getName().startsWith("org.flow."));

        Collection<BeanDefinition<jakarta.validation.ConstraintValidator>> jakartaDefinitions =
            applicationContext.getBeanDefinitions(jakarta.validation.ConstraintValidator.class);
        assertThat(jakartaDefinitions)
            .noneMatch(definition -> definition.getBeanType().getName().startsWith("org.flow."));

        Set<ConstraintViolation<HostPayload>> invalidHost = micronautValidator.validate(HostPayload.from(" "));
        assertThat(invalidHost).hasSize(1);
        assertThat(micronautValidator.validate(HostPayload.from("ok"))).isEmpty();
    }

    /**
     * 验证纯 Java {@link FlowValidationService} 支持 {@link Property} 解包、
     * {@link FileInput} 默认值规则以及无参数退化的 {@code @DurationMin} 精确边界校验。
     */
    @Test
    void shouldValidateFlowModelsWithPureJavaFlowValidationService() {
        FileInput invalidFileInput = FileInput.builder()
            .id("file")
            .type(Type.FILE)
            .defaults(Property.ofValue(URI.create("https://example.com/a.txt")))
            .build();
        assertThat(flowValidationService.isValid(invalidFileInput)).isPresent();

        FileInput validFileInput = FileInput.builder()
            .id("file")
            .type(Type.FILE)
            .defaults(Property.ofValue(URI.create("file:///tmp/a.txt")))
            .build();
        assertThat(flowValidationService.isValid(validFileInput)).isEmpty();

        Quota invalidQuota = Quota.builder()
            .duration(Duration.ofSeconds(59))
            .limit(10L)
            .behavior(Quota.Behavior.FAIL)
            .build();
        assertThat(flowValidationService.isValid(invalidQuota)).isPresent();

        Quota validQuota = Quota.builder()
            .duration(Duration.ofMinutes(1))
            .limit(10L)
            .behavior(Quota.Behavior.FAIL)
            .build();
        assertThat(flowValidationService.isValid(validQuota)).isEmpty();

        Sleep invalidSleep = Sleep.builder()
            .id("sleep")
            .type(Sleep.class.getName())
            .duration(Property.ofValue(Duration.ZERO))
            .build();
        assertThat(flowValidationService.isValid(invalidSleep)).isPresent();

        Sleep validSleep = Sleep.builder()
            .id("sleep")
            .type(Sleep.class.getName())
            .duration(Property.ofValue(Duration.ofSeconds(1)))
            .build();
        assertThat(flowValidationService.isValid(validSleep)).isEmpty();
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
