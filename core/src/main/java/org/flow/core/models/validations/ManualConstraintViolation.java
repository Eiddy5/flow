package org.flow.core.models.validations;

import java.util.Set;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import jakarta.validation.metadata.ConstraintDescriptor;
import lombok.Getter;

@Getter
public class ManualConstraintViolation<T> implements ConstraintViolation<T> {
    private String message;
    private T rootBean;
    private Class<T> rootBeanClass;
    private Object leafBean;
    private Path propertyPath;
    private Object invalidValue;

    /**
     * 构造单条手工约束违例记录。
     *
     * @param message 违例描述文本
     * @param rootBean 校验根对象
     * @param rootBeanClass 校验根对象类型
     * @param leafBean 触发违例的叶子对象
     * @param propertyPath 触发违例的属性路径
     * @param invalidValue 触发违例的实际值
     */
    private ManualConstraintViolation(
        String message,
        T rootBean,
        Class<T> rootBeanClass,
        Object leafBean,
        Path propertyPath,
        Object invalidValue) {
        this.message = message;
        this.rootBean = rootBean;
        this.rootBeanClass = rootBeanClass;
        this.leafBean = leafBean;
        this.propertyPath = propertyPath;
        this.invalidValue = invalidValue;
    }

    /**
     * 创建叶子对象与根对象相同的约束违例记录。
     *
     * @param message 违例描述文本
     * @param object 根对象
     * @param cls 根对象类型
     * @param propertyPath 属性路径字符串，为空时记为空字符串
     * @param invalidValue 触发违例的值
     * @param <T> 根对象类型
     * @return 新的 {@link ManualConstraintViolation} 实例
     */
    public static <T> ManualConstraintViolation<T> of(
        String message,
        T object,
        Class<T> cls,
        String propertyPath,
        Object invalidValue) {
        return of(message, object, cls, object, propertyPath, invalidValue);
    }

    /**
     * 创建可指定独立叶子对象的约束违例记录，以便 {@link ViolationPaths} 渲染任务或输入友好路径。
     *
     * @param message 违例描述文本
     * @param rootBean 根对象
     * @param cls 根对象类型
     * @param leafBean 实际触发违例的叶子对象
     * @param propertyPath 属性路径字符串，为 {@code null} 时按空字符串处理
     * @param invalidValue 触发违例的值
     * @param <T> 根对象类型
     * @return 新的 {@link ManualConstraintViolation} 实例
     */
    public static <T> ManualConstraintViolation<T> of(
        String message,
        T rootBean,
        Class<T> cls,
        Object leafBean,
        String propertyPath,
        Object invalidValue) {
        String safePath = propertyPath == null ? "" : propertyPath;
        return new ManualConstraintViolation<>(
            message,
            rootBean,
            cls,
            leafBean,
            new ManualPath(new ManualPropertyNode(safePath)),
            invalidValue
        );
    }

    public static <T> ConstraintViolationException toConstraintViolationException(
        String message,
        T object,
        Class<T> cls,
        String propertyPath,
        Object invalidValue) {
        return new ConstraintViolationException(
            Set.of(
                of(
                    message,
                    object,
                    cls,
                    propertyPath,
                    invalidValue
                )
            )
        );
    }

    public static <T> ConstraintViolationException toConstraintViolationException(
        Set<? extends ConstraintViolation<?>> constraintViolations) {
        return new ConstraintViolationException(constraintViolations);
    }

    public String getMessageTemplate() {
        return "{messageTemplate}";
    }

    public Object[] getExecutableParameters() {
        return new Object[0];
    }

    public Object getExecutableReturnValue() {
        return null;
    }

    @Override
    public ConstraintDescriptor<?> getConstraintDescriptor() {
        return null;
    }

    @Override
    public <C> C unwrap(Class<C> type) {
        throw new IllegalArgumentException("Type " + type.getName() + " not supported for unwrapping.");
    }
}
