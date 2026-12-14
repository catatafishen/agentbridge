package com.github.catatafishen.agentbridge.psi.tools;

import com.github.catatafishen.agentbridge.psi.ToolError;
import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.github.catatafishen.agentbridge.psi.ToolUtils;
import com.github.catatafishen.agentbridge.services.ToolDefinition;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Abstract base class for all individual tool implementations.
 * Each concrete tool subclass defines its identity, behavior flags,
 * and execution logic in a single self-contained class.
 *
 * @see ToolDefinition
 */
public abstract class Tool implements ToolDefinition {

    protected final Project project;
    protected final PlatformFacade platform;
    protected String argumentsHash;

    protected Tool(Project project) {
        this(project, PlatformFacade.application());
    }

    /**
     * Constructor for unit tests — accessible from subclasses in any package.
     *
     * <p>Use {@code DirectPlatformFacade} (in the test source tree) to run threading
     * operations synchronously without requiring a running IntelliJ Platform:
     * <pre>
     *     MyTool tool = new MyTool(project, new DirectPlatformFacade());
     * </pre>
     */
    protected Tool(Project project, PlatformFacade platform) {
        this.project = project;
        this.platform = platform;
    }

    @Override
    public @NotNull ToolResult execute(@NotNull JsonObject args, @Nullable String argumentsHash) throws Exception {
        this.argumentsHash = argumentsHash;
        String validationError = validateRequiredParams(args);
        if (validationError != null) return ToolResult.error(validationError);
        ToolResult raw = executeForResult(args);
        String warning = buildUnknownParamsWarning(args);
        // Only prepend warning to successful results — never obscure errors
        if (warning == null || raw.isError()) return raw;
        return raw.withContent(warning + raw.contentOrEmpty());
    }

    /**
     * Runs the tool and returns a structured result. The default wraps the String-based
     * {@link #execute(JsonObject)}; override it to return something text cannot carry, such as images.
     */
    protected @NotNull ToolResult executeForResult(@NotNull JsonObject args) throws Exception {
        return ToolResult.of(execute(args));
    }

    /**
     * Marks a message as a failure so it survives the {@link #execute(JsonObject)} String contract.
     *
     * <p>Results returned from the String-based {@code execute} are classified by
     * {@link ToolError#isError(String)}, which looks for an {@code "Error"} prefix. A failure
     * message phrased naturally ({@code "Failed to close terminal 'x'"}) therefore reaches the
     * agent as a <em>successful</em> tool call. Wrapping it here restores the prefix without
     * forcing every call site to remember it; messages that already carry one are returned
     * unchanged.</p>
     *
     * @param message the failure description, with or without an existing {@code "Error"} prefix
     * @return a message that {@link ToolError#isError(String)} recognises as an error
     */
    protected static @NotNull String err(@NotNull String message) {
        return ToolError.isError(message) ? message : "Error: " + message;
    }

    private @Nullable String validateRequiredParams(@NotNull JsonObject args) {
        com.google.gson.JsonArray required = inputSchema().getAsJsonArray(KEY_REQUIRED);
        if (required == null || required.isEmpty()) return null;
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (com.google.gson.JsonElement el : required) {
            String key = el.getAsString();
            com.google.gson.JsonElement value = args.get(key);
            if (value == null || value.isJsonNull()) missing.add(key);
        }
        if (missing.isEmpty()) return null;
        return "Error: missing required parameter(s): " + missing
            + ". Received keys: " + args.keySet()
            + ". Check the tool schema and retry with all required parameters.";
    }

    /**
     * Prefix reserved for arguments injected by the plugin itself rather than supplied by the agent
     * — for example the {@code _env.*} entries that {@code Hook.setEnv} adds for
     * {@link com.github.catatafishen.agentbridge.psi.tools.infrastructure.RunCommandTool}. They are
     * deliberately absent from every tool schema, so they must be excluded from the unknown-parameter
     * check: reporting them told the agent its own call was malformed and that the value had been
     * dropped, when in fact the tool consumed it.
     */
    private static final String INTERNAL_PARAM_PREFIX = "_";

    private @Nullable String buildUnknownParamsWarning(@NotNull JsonObject args) {
        JsonObject schema = effectiveInputSchema();
        if (schema == null) return null;
        JsonObject properties = schema.getAsJsonObject(KEY_PROPERTIES);
        if (properties == null) return null;
        java.util.Set<String> unknownParams = new java.util.LinkedHashSet<>(args.keySet());
        unknownParams.removeAll(properties.keySet());
        unknownParams.removeIf(name -> name.startsWith(INTERNAL_PARAM_PREFIX));
        if (unknownParams.isEmpty()) return null;
        return "NOTE: Unknown parameter(s) " + unknownParams + " were passed to tool '" + id() + "' and ignored.\n\n"
            + "Correct usage for '" + id() + "':\n"
            + "Description: " + description() + "\n\n"
            + "Input schema:\n"
            + new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(schema)
            + "\n\n---\n\n";
    }

    // category() is inherited from ToolDefinition — subclasses must implement it

    @Override
    public @NotNull JsonObject inputSchema() {
        return schema();
    }

    @Override
    public boolean hasExecutionHandler() {
        return true;
    }

    // ── Shared utilities ─────────────────────────────────────

    // ── Schema builder helpers ─────────────────────────────────

    protected static final String TYPE_STRING = "string";
    protected static final String TYPE_BOOLEAN = "boolean";
    protected static final String TYPE_INTEGER = "integer";
    protected static final String TYPE_ARRAY = "array";
    protected static final String TYPE_OBJECT = "object";

    private static final String KEY_TYPE = "type";
    private static final String KEY_PROPERTIES = "properties";
    private static final String KEY_REQUIRED = "required";
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_DEFAULT = "default";
    private static final String KEY_ITEMS = "items";

    /**
     * Type-safe parameter definition for MCP tool schemas.
     * Use factory methods to clearly distinguish required from optional parameters.
     */
    protected record Param(String name, String type, String description,
                           @Nullable Object defaultValue, boolean required) {

        public static Param required(String name, String type, String description) {
            return new Param(name, type, description, null, true);
        }

        public static Param optional(String name, String type, String description) {
            return new Param(name, type, description, null, false);
        }

        public static Param optional(String name, String type, String description, Object defaultValue) {
            return new Param(name, type, description, defaultValue, false);
        }
    }

    protected static com.google.gson.JsonObject schema(Param... params) {
        com.google.gson.JsonObject root = new com.google.gson.JsonObject();
        root.addProperty(KEY_TYPE, TYPE_OBJECT);
        com.google.gson.JsonObject props = new com.google.gson.JsonObject();
        com.google.gson.JsonArray req = new com.google.gson.JsonArray();
        for (Param p : params) {
            com.google.gson.JsonObject prop = new com.google.gson.JsonObject();
            prop.addProperty(KEY_TYPE, p.type());
            prop.addProperty(KEY_DESCRIPTION, p.description());
            if (p.defaultValue() != null) {
                switch (p.defaultValue()) {
                    case String s -> prop.addProperty(KEY_DEFAULT, s);
                    case Number n -> prop.addProperty(KEY_DEFAULT, n);
                    case Boolean b -> prop.addProperty(KEY_DEFAULT, b);
                    default -> { /* unsupported default value type — skip */ }
                }
            }
            if (TYPE_ARRAY.equals(p.type())) {
                com.google.gson.JsonObject items = new com.google.gson.JsonObject();
                items.addProperty(KEY_TYPE, TYPE_STRING);
                prop.add(KEY_ITEMS, items);
            }
            props.add(p.name(), prop);
            if (p.required()) {
                req.add(p.name());
            }
        }
        root.add(KEY_PROPERTIES, props);
        root.add(KEY_REQUIRED, req);
        return root;
    }

    protected static void addArrayItems(com.google.gson.JsonObject schema, String propName) {
        com.google.gson.JsonObject prop = schema.getAsJsonObject(KEY_PROPERTIES).getAsJsonObject(propName);
        com.google.gson.JsonObject items = new com.google.gson.JsonObject();
        items.addProperty(KEY_TYPE, TYPE_STRING);
        prop.add(KEY_ITEMS, items);
    }

    /**
     * Replaces the auto-generated {@code items: {type: string}} for an array property with a proper
     * object schema so that MCP clients can validate and autocomplete the object's fields.
     *
     * <p>Use when an array parameter holds structured objects (not plain strings).
     * The item parameters are treated as object properties; their {@code required} flag is ignored
     * (object-level required arrays inside array items are not widely supported by clients).
     */
    protected static void addObjectArrayItems(com.google.gson.JsonObject schema, String propName, Param... itemParams) {
        com.google.gson.JsonObject prop = schema.getAsJsonObject(KEY_PROPERTIES).getAsJsonObject(propName);
        com.google.gson.JsonObject items = new com.google.gson.JsonObject();
        items.addProperty(KEY_TYPE, TYPE_OBJECT);
        com.google.gson.JsonObject itemProps = new com.google.gson.JsonObject();
        for (Param p : itemParams) {
            com.google.gson.JsonObject pDef = new com.google.gson.JsonObject();
            pDef.addProperty(KEY_TYPE, p.type());
            pDef.addProperty(KEY_DESCRIPTION, p.description());
            itemProps.add(p.name(), pDef);
        }
        items.add(KEY_PROPERTIES, itemProps);
        prop.add(KEY_ITEMS, items);
    }

    protected static void addDictProperty(com.google.gson.JsonObject schema, String name, String description) {
        com.google.gson.JsonObject prop = new com.google.gson.JsonObject();
        prop.addProperty(KEY_TYPE, TYPE_OBJECT);
        prop.addProperty(KEY_DESCRIPTION, description);
        prop.add(KEY_PROPERTIES, new com.google.gson.JsonObject());
        com.google.gson.JsonObject additionalProps = new com.google.gson.JsonObject();
        additionalProps.addProperty(KEY_TYPE, TYPE_STRING);
        prop.add("additionalProperties", additionalProps);
        schema.getAsJsonObject(KEY_PROPERTIES).add(name, prop);
    }

    /**
     * Reads the file path from args. Returns null if "path" is absent or null.
     */
    @Nullable
    protected static String readPathParam(@NotNull JsonObject args) {
        if (args.has("path") && !args.get("path").isJsonNull())
            return args.get("path").getAsString();
        return null;
    }

    protected VirtualFile resolveVirtualFile(String path) {
        return ToolUtils.resolveVirtualFile(project, path);
    }

    /**
     * Resolves a VirtualFile by path, falling back to a synchronous VFS refresh when
     * {@code findFileByPath} returns null.
     * This handles the case where IntelliJ's VFS cache is stale (e.g. a file was just
     * created by another tool and the file-watcher event hasn't fired yet).
     * <p>
     * Must be called from a background thread (not the EDT) and outside any ReadAction,
     * because {@link com.intellij.openapi.vfs.LocalFileSystem#refreshAndFindFileByPath} emits VFS events that require a write lock.
     */
    protected VirtualFile refreshAndFindVirtualFile(String path) {
        return ToolUtils.refreshAndFindVirtualFile(project, path);
    }

    protected String relativize(String basePath, String filePath) {
        return ToolUtils.relativize(basePath, filePath);
    }

    /**
     * @param runId identifies the run's Run tab; see {@link RunPanelExecutor#RUN_ID_KEY}
     */
    protected record ProcessResult(int exitCode, String output, boolean timedOut, String runId) {
    }

    @SuppressWarnings("java:S112") // generic exception caught at JSON-RPC dispatch level
    protected ProcessResult executeInRunPanel(
        com.intellij.execution.configurations.GeneralCommandLine cmd,
        String title, int timeoutSec) throws Exception {
        RunPanelExecutor.RunResult result = RunPanelExecutor.execute(project, cmd, title, timeoutSec);
        return new ProcessResult(result.exitCode(), result.output(), result.timedOut(), result.runId());
    }

}
