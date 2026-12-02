package org.flow.core.runners.pebble.functions;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.flow.core.runners.LocalPath;
import org.flow.core.runners.LocalPathFactory;
import org.flow.core.runners.configuration.LocalFilesConfiguration;
import org.flow.core.storages.*;
import org.flow.core.utils.Slugify;

import io.pebbletemplates.pebble.error.PebbleException;
import io.pebbletemplates.pebble.template.EvaluationContext;
import io.pebbletemplates.pebble.template.PebbleTemplate;
import jakarta.inject.Inject;
import jakarta.inject.Provider;

abstract class AbstractFileFunction implements FlowFunction {
    static final String SCHEME_NOT_SUPPORTED_ERROR = "Cannot process the URI %s: scheme not supported.";
    static final String FLOW_SCHEME = "flow:///";
    static final String TRIGGER = "trigger";
    static final String TENANT_ID = "tenantId";
    static final String ID = "id";
    static final String PATH = "path";

    private static final Pattern EXECUTION_FILE = Pattern.compile("[^/]+/executions/.*/tasks/.*/.*");

    @Inject
    protected Provider<StorageInterface> storageInterface;

    @Inject
    protected Provider<LocalPathFactory> localPathFactory;

    @Inject
    protected LocalFilesConfiguration localFilesConfiguration;

    @SuppressWarnings("unchecked")
    @Override
    public Object execute(Map<String, Object> args, PebbleTemplate self, EvaluationContext context, int lineNumber) {
        if (!args.containsKey(PATH)) {
            throw new PebbleException(null, getErrorMessage(), lineNumber, self.getName());
        }

        Object path = args.get(PATH);

        try {
            URI fileUri;
            Map<String, String> flow = (Map<String, String>) context.getVariable("flow");
            String tenantId = flow.get(TENANT_ID);

            if (path instanceof URI uri) {
                fileUri = uri;
            } else if (path instanceof String str) {
                fileUri = URI.create(str);
            } else {
                throw new PebbleException(null, "Unable to read the file " + path, lineNumber, self.getName());
            }

            if (StorageContext.FLOW_SCHEME.equals(fileUri.getScheme())) {
                checkAllowedFile(context, fileUri);
            } else if (LocalPath.FILE_SCHEME.equals(fileUri.getScheme())) {
                if (!localFilesConfiguration.enableFileFunctions()) {
                    throw new SecurityException("The file:// protocol has been disabled inside the Flow configuration.");
                }
            } else {
                throw new IllegalArgumentException(SCHEME_NOT_SUPPORTED_ERROR.formatted(path));
            }
            return fileFunction(context, fileUri, tenantId, args);
        } catch (IOException | IllegalArgumentException e) { // IllegalArgumentException may be thrown for path traversal, catch it to have proper error handling
            throw new PebbleException(e, e.getMessage(), lineNumber, self.getName());
        }
    }

    @Override
    public List<String> getArgumentNames() {
        return List.of(PATH);
    }

    @Override
    public Map<String, String> getArgumentDefaults() {
        return Map.of(
            PATH, "outputs.download.uri"
        );
    }

    protected abstract String getErrorMessage();

    protected abstract Object fileFunction(EvaluationContext context, URI path, String tenantId, Map<String, Object> args) throws IOException;

    boolean isFileUriValid(String flowId, String executionId, URI path) {
        // Internal storage URI should be: flow:///$flowId/executions/$executionId/tasks/$taskName/$taskRunId/$random.ion or flow:///$flowId/executions/$executionId/trigger/$triggerName/$random.ion
        // We check that the file is for the given flow execution
        if (flowId == null || executionId == null) {
            return false;
        }

        String executionAuthorizedBasePath = FLOW_SCHEME + Slugify.of(flowId) + "/executions/" + executionId + "/";
        return path.toString().startsWith(executionAuthorizedBasePath);
    }

    @SuppressWarnings("unchecked")
    private void checkAllowedFile(EvaluationContext context, URI path) {
        Map<String, String> flow = (Map<String, String>) context.getVariable("flow");
        Map<String, String> execution = (Map<String, String>) context.getVariable("execution");

        // check if the file is from the current execution, the parent execution or another execution within the same tenant
        if (execution != null && isFileUriValid(flow.get(ID), execution.get(ID), path)) {
            return;
        }
        if (isFileFromParentExecution(context, path)) {
            return;
        }
        String relativePath = path.toString().substring(FLOW_SCHEME.length());
        if (!EXECUTION_FILE.matcher(relativePath).matches()) {
            throw new IllegalArgumentException("Unable to read the file '" + path + "' as it is not an execution file");
        }
    }

    @SuppressWarnings("unchecked")
    private boolean isFileFromParentExecution(EvaluationContext context, URI path) {
        if (context.getVariable(TRIGGER) != null) {
            // if there is a trigger of type execution, we also allow accessing a file from the parent execution
            Map<String, String> trigger = (Map<String, String>) context.getVariable(TRIGGER);

            return isFileUriValid(trigger.get("flowId"), trigger.get("executionId"), path);
        }
        return false;
    }
}
