package org.flow.plugin.core.purge;

import java.util.List;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.SystemTask;
import org.flow.core.runners.RunContext;

/**
 * Base contract for purge tasks.
 */
public interface PurgeTask<T> extends SystemTask {
    Property<String> filterPattern();

    String filterTargetExtractor(T item);

    default List<T> filterItems(RunContext runContext, List<T> items) throws IllegalVariableEvaluationException {
        String renderedFilterPattern = runContext.render(this.filterPattern()).as(String.class).orElse(null);
        if (StringUtils.isNotBlank(renderedFilterPattern)) {
            return items.stream()
                .filter(item -> FilenameUtils.wildcardMatch(filterTargetExtractor(item), renderedFilterPattern))
                .toList();
        }
        return items;
    }
}
