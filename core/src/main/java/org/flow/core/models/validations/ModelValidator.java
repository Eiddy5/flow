package org.flow.core.models.validations;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import lombok.Getter;
import org.flow.core.models.property.PropertyValueExtractor;
import org.hibernate.validator.HibernateValidator;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;

import io.micronaut.context.BeanContext;
import io.micronaut.context.exceptions.NoSuchBeanException;
import io.micronaut.core.reflect.InstantiationUtils;
import io.micronaut.inject.DisposableBeanDefinition;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorFactory;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

@Singleton
public class ModelValidator {
    private final ValidatorFactory validatorFactory;
    /**
     * -- GETTER --
     *  返回 Flow 内部私有的 Jakarta
     *  实例，供插件配置工厂与运行上下文复用。
     *  返回对象与当前
     *  共享同一生命周期，不应由调用方关闭。
     *
     * @return Flow 专属的 {@link Validator} 实例，永不为 {@code null}
     */
    @Getter
    private Validator validator;

    /**
     * 使用 Flow 内部私有的 Hibernate Validator 工厂初始化模型校验器。
     * 该实例不向 Micronaut 容器注册或替换全局 {@link Validator}、{@link ValidatorFactory} 或值提取器，
     * 以避免污染宿主应用的校验体系。
     *
     * @param beanContext Micronaut Bean 上下文，用于创建带依赖注入的 Flow 自定义约束校验器，不能为 {@code null}
     * @throws NullPointerException 当 {@code beanContext} 为 {@code null} 时抛出
     */
    @Inject
    public ModelValidator(BeanContext beanContext) {
        Objects.requireNonNull(beanContext, "beanContext must not be null");
        this.validatorFactory = buildValidatorFactory(beanContext);
        this.validator = this.validatorFactory.getValidator();
    }

    /**
     * 对模型对象执行 Bean Validation 校验，并在存在违规时抛出 {@link FlowConstraintViolationException}。
     *
     * @param model 待校验的模型对象；不能为 {@code null}
     * @param <T> 模型对象类型
     * @throws ConstraintViolationException 当模型存在至少一条校验违规时抛出
     */
    public <T> void validate(T model) throws ConstraintViolationException {
        this.isValid(model)
            .ifPresent(s ->
            {
                throw s;
            });
    }

    /**
     * 对模型对象执行 Bean Validation 校验并返回全部约束违规集合，不抛出业务校验异常。
     *
     * @param model 待校验的模型对象；不能为 {@code null}
     * @param <T> 模型对象类型
     * @return 校验违规集合；全部通过时返回空集合
     */
    public <T> Set<ConstraintViolation<T>> validateViolations(T model) {
        return validator.validate(model);
    }

    /**
     * 对模型对象执行 Bean Validation 校验，并将违规结果包装为可选的 {@link ConstraintViolationException}。
     *
     * @param model 待校验的模型对象；不能为 {@code null}
     * @param <T> 模型对象类型
     * @return 存在违规时返回包含 {@link FlowConstraintViolationException} 的 {@link Optional}，否则返回空 {@link Optional}
     */
    public <T> Optional<ConstraintViolationException> isValid(T model) {
        Set<ConstraintViolation<T>> violations = validateViolations(model);

        if (!violations.isEmpty()) {
            return Optional.of(new FlowConstraintViolationException(violations));
        }

        return Optional.empty();
    }

    /**
     * 容器销毁时关闭内部私有的 {@link ValidatorFactory}，释放校验元数据与资源。
     */
    @PreDestroy
    void close() {
        if (validatorFactory != null) {
            validatorFactory.close();
        }
    }

    /**
     * 构建 Flow 专属的 Hibernate {@link ValidatorFactory}，显式绑定 Provider 并忽略外部 XML 配置。
     *
     * @param beanContext 用于实例化带依赖注入的约束校验器的 Bean 上下文，不能为 {@code null}
     * @return 初始化完成的私有 {@link ValidatorFactory}
     */
    private static ValidatorFactory buildValidatorFactory(BeanContext beanContext) {
        return Validation.byProvider(HibernateValidator.class)
            .configure()
            .messageInterpolator(new ParameterMessageInterpolator())
            .constraintValidatorFactory(new BeanContextConstraintValidatorFactory(beanContext))
            .addValueExtractor(new PropertyValueExtractor())
            .ignoreXmlConfiguration()
            .buildValidatorFactory();
    }

    private static class BeanContextConstraintValidatorFactory implements ConstraintValidatorFactory {
        private BeanContext beanContext;

        /**
         * 创建绑定到指定 {@link BeanContext} 的私有约束校验器工厂。
         *
         * @param beanContext 用于解析并创建自定义约束校验器 Bean 的上下文，不能为 {@code null}
         */
        BeanContextConstraintValidatorFactory(BeanContext beanContext) {
            this.beanContext = beanContext;
        }

        /**
         * 优先通过 {@link BeanContext#createBean(Class)} 创建约束校验器实例以支持依赖注入；
         * 当目标类型未注册为 Bean 时回退为反射无参实例化。
         *
         * @param key 约束校验器实现类，不能为 {@code null}
         * @param <T> 约束校验器类型
         * @return 校验器实例
         */
        @Override
        public <T extends ConstraintValidator<?, ?>> T getInstance(Class<T> key) {
            try {
                return beanContext.createBean(key);
            } catch (NoSuchBeanException e) {
                return InstantiationUtils.instantiate(key);
            }
        }

        /**
         * 释放通过 {@link BeanContext} 创建且实现销毁契约的约束校验器实例。
         *
         * @param instance 待释放的约束校验器实例，为 {@code null} 时不执行操作
         */
        @Override
        @SuppressWarnings("unchecked")
        public void releaseInstance(ConstraintValidator<?, ?> instance) {
            if (instance == null) {
                return;
            }
            beanContext.findBeanDefinition(instance.getClass())
                .filter(DisposableBeanDefinition.class::isInstance)
                .ifPresent(bd -> ((DisposableBeanDefinition<ConstraintValidator<?, ?>>) bd).dispose(beanContext, instance));
        }
    }
}
