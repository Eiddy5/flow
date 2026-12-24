package org.flow.core.validations.extractors;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import org.flow.core.models.property.Property;
import org.flow.core.validations.FlowValidationService;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import jakarta.validation.ConstraintViolation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;

@MicronautTest
public class PropertyValueExtractorTest {

    @Inject
    private FlowValidationService flowValidationService;

    /**
     * 验证 Flow 私有模型校验器能解包 {@link Property} 中的整数值并执行约束校验。
     */
    @Test
    public void should_extract_and_validate_integer_value() {
        DynamicPropertyDto dto = new DynamicPropertyDto(Property.ofValue(20), Property.ofValue("Test"));
        Set<ConstraintViolation<DynamicPropertyDto>> violations = flowValidationService.validateViolations(dto);
        assertTrue(violations.isEmpty());

        dto = new DynamicPropertyDto(Property.ofValue(5), Property.ofValue("Test"));
        violations = flowValidationService.validateViolations(dto);
        assertThat(violations.size()).isEqualTo(1);
        ConstraintViolation<DynamicPropertyDto> violation = violations.stream().findFirst().get();
        assertThat(violation.getMessage()).isEqualTo("must be greater than or equal to 10");
    }

    /**
     * 验证 {@code Property<List<@Valid X>>} 能在 Flow 私有校验器中级联校验列表元素。
     */
    // @Valid only cascades into a Property's list elements when it is on the type argument
    // (Property<List<@Valid X>>), never when it is on the field.
    @Test
    public void should_cascade_valid_into_property_list_elements() {
        DynamicPropertyDto blank = new DynamicPropertyDto(
            Property.ofValue(20), Property.ofValue("Test"), Property.ofValue(List.of(new NestedDto(" ")))
        );
        Set<ConstraintViolation<DynamicPropertyDto>> violations = flowValidationService.validateViolations(blank);
        assertThat(violations).isNotEmpty();
        assertThat(violations.stream().findFirst().get().getPropertyPath().toString()).contains("list").contains("id");

        DynamicPropertyDto valid = new DynamicPropertyDto(
            Property.ofValue(20), Property.ofValue("Test"), Property.ofValue(List.of(new NestedDto("ok")))
        );
        assertThat(flowValidationService.validateViolations(valid)).isEmpty();
    }

    /**
     * 验证未渲染的动态表达式属性在保存期校验时会被跳过。
     */
    @Test
    public void should_not_cascade_valid_into_an_unrendered_expression() {
        DynamicPropertyDto dto = new DynamicPropertyDto(
            Property.ofValue(20), Property.ofValue("Test"), Property.ofExpression("{{ x }}")
        );

        assertThat(flowValidationService.validateViolations(dto)).isEmpty();
    }

}
