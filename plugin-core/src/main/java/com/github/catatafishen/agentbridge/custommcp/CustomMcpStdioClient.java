package com.github.catatafishen.agentbridge.custommcp;

import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.execution.configurations.PathEnvironmentVariableUtil;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * MCP client that communicates with a local subprocess via stdin/stdout
 * (MCP stdio transport). Each JSON-RPC message is a single line (delimited
 * by {@code \n}) on each stream.
 */
public final class CustomMcpStdioClient implements AutoCloseable, McpToolCaller {

    private static final Logger LOG = Logger.getInstance(CustomMcpStdioClient.class);
    private static final Gson GSON = new Gson();
    private static final String PROTOCOL_VERSION = "2025-03-26";
    private static final int INIT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 60_000;

    private final String command;
    private final List<String> args;
    private final Map<String, String> environment;
    @Nullable
    private final Path workingDirectory;
    private final AtomicInteger requestId = new AtomicInteger(1);

    /**
     * Serializes whole request/response exchanges on the single stdin/stdout pipe pair.
     * Deliberately an explicit lock rather than {@code synchronized}: the exchange polls stdout
     * with short sleeps while it must keep exclusive access, and {@code Object.wait()} (the
     * alternative to sleeping under a monitor) would release the monitor and let another caller
     * interleave its request and consume this caller's response.
     */
    private final ReentrantLock exchangeLock = new ReentrantLock();

    private Process process;
    private Writer stdin;
    private BufferedReader stdout;
    private BufferedReader stderr;
    private volatile boolean closed;

    public CustomMcpStdioClient(
        @NotNull String command,
        @NotNull List<String> args,
        @NotNull Map<String, String> environment
    ) {
        this(command, args, environment, null);
    }

    public CustomMcpStdioClient(@NotNull CustomMcpLaunchSpec spec) {
        this(spec.command(), spec.args(), spec.environment(), spec.workingDirectory());
    }

    private CustomMcpStdioClient(
        @NotNull String command,
        @NotNull List<String> args,
        @NotNull Map<String, String> environment,
        @Nullable Path workingDirectory
    ) {
        this.command = command;
        this.args = args;
        this.environment = environment;
        this.workingDirectory = workingDirectory;
    }

    /**
     * Starts the subprocess and sends the MCP {@code initialize} handshake.
     * Must be called once before {@link #listTools()} or {@link #callTool}.
     *
     * @throws IOException if the process cannot be started or initialization fails
     */
    public void initialize() throws IOException {
        if (closed) throw new IOException("Client is closed");

        List<String> fullCommand = new ArrayList<>();
        // ProcessBuilder does no PATHEXT lookup, so on Windows a bare "npx" would not find npm's npx.cmd shim.
        // No-op on other platforms; the stored config keeps the portable bare name.
        fullCommand.add(PathEnvironmentVariableUtil.findExecutableInWindowsPath(command));
        fullCommand.addAll(args);

        ProcessBuilder pb = new ProcessBuilder(fullCommand);
        pb.redirectErrorStream(false);
        Map<String, String> env = pb.environment();
        env.putAll(environment);
        if (workingDirectory != null) {
            if (!Files.isDirectory(workingDirectory)) {
                throw new IOException("Error: working directory does not exist: " + workingDirectory);
            }
            pb.directory(workingDirectory.toFile());
        }

        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IOException("Failed to start MCP server process: " + command + " " + args, e);
        }

        stdin = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8);
        stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        stderr = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8));

        JsonObject params = new JsonObject();
        params.addProperty("protocolVersion", PROTOCOL_VERSION);
        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", new JsonObject());
        params.add("capabilities", capabilities);
        JsonObject clientInfo = new JsonObject();
        clientInfo.addProperty("name", "agentbridge");
        clientInfo.addProperty("version", "1.0");
        params.add("clientInfo", clientInfo);

        JsonObject response = sendRequestInternal("initialize", params, INIT_TIMEOUT_MS);
        CustomMcpClient.parseInitializeResult(response);
        sendJsonLine("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    }

    /**
     * Retrieves the list of tools from the stdio MCP server.
     *
     * @return list of discovered tools; empty if the server reports none
     * @throws IOException on communication or protocol error
     */
    @NotNull
    public List<CustomMcpClient.ToolInfo> listTools() throws IOException {
        JsonObject response = sendRequest("tools/list", new JsonObject());
        return CustomMcpClient.parseToolList(response);
    }

    /**
     * Calls a tool on the stdio MCP server with the given arguments.
     */
    @Override
    @NotNull
    public ToolResult callTool(@NotNull String toolName, @NotNull JsonObject arguments) {
        try {
            JsonObject params = new JsonObject();
            params.addProperty("name", toolName);
            params.add("arguments", arguments);

            return CustomMcpResults.fromResponse(sendRequest("tools/call", params));
        } catch (IOException e) {
            LOG.warn("Failed to call tool '" + toolName + "' on stdio server " + command, e);
            return ToolResult.error("Error: failed to call tool on " + command + ": " + e.getMessage());
        }
    }

    /**
     * Whether the subprocess was started, has not exited, and this client has not been closed.
     * A server that crashed or exited on its own reports {@code false}, so the registrar starts a new one.
     */
    public boolean isAlive() {
        Process p = process;
        return !closed && p != null && p.isAlive();
    }

    /**
     * Closes the stdin, stdout, and stderr streams, then destroys the subprocess.
     * Waits up to 2 seconds for the process to exit before forcibly destroying it.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;

        // A stream that fails to close is abandoned either way: the process is destroyed below.
        try {
            if (stdin != null) stdin.close();
        } catch (IOException ignored) {
            // See above: nothing to recover.
        }
        try {
            if (stdout != null) stdout.close();
        } catch (IOException ignored) {
            // See above: nothing to recover.
        }
        try {
            if (stderr != null) stderr.close();
        } catch (IOException ignored) {
            // See above: nothing to recover.
        }
        if (process != null) {
            process.destroy();
            try {
                process.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }

    @NotNull
    private JsonObject sendRequest(@NotNull String method, @NotNull JsonObject params) throws IOException {
        return sendRequestInternal(method, params, READ_TIMEOUT_MS);
    }

    @NotNull
    private JsonObject sendRequestInternal(
        @NotNull String method,
        @NotNull JsonObject params,
        int timeoutMs
    ) throws IOException {
        try {
            exchangeLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting to send request " + method, e);
        }
        try {
            return exchange(method, params, timeoutMs);
        } finally {
            exchangeLock.unlock();
        }
    }

    @NotNull
    private JsonObject exchange(
        @NotNull String method,
        @NotNull JsonObject params,
        int timeoutMs
    ) throws IOException {
        if (closed) throw new IOException("Client is closed");

        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        int id = requestId.getAndIncrement();
        request.addProperty("id", id);
        request.addProperty("method", method);
        request.add("params", params);

        sendJsonLine(GSON.toJson(request));

        // Drain any stderr lines (MCP servers log there) to avoid deadlock
        drainStderr();

        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            // readResponseLine only checks the deadline while stdout is empty, so a server that keeps
            // emitting unmatched lines would otherwise hold this loop (and the exchange lock) forever.
            if (System.currentTimeMillis() >= deadline) {
                throw new IOException("Read timeout after " + timeoutMs + "ms for method " + method);
            }
            String responseLine;
            try {
                responseLine = readResponseLine(method, timeoutMs, deadline);
            } catch (IOException e) {
                if (e.getMessage() != null && e.getMessage().contains("Read timeout")) throw e;
                throw new IOException("Failed to read from MCP server process", e);
            }
            JsonObject response = parseResponseFor(responseLine, id);
            if (response != null) {
                return response;
            }
        }
    }

    /**
     * Returns the parsed line if it is the response to request {@code id}, otherwise {@code null}.
     * Only a message carrying our id and no method is our response. Blank lines, non-JSON output,
     * notifications, server-initiated requests and stale replies (e.g. from a timed-out call) are
     * skipped, otherwise every later call would receive the previous call's result.
     */
    @Nullable
    private static JsonObject parseResponseFor(@NotNull String line, int id) {
        if (line.isBlank()) return null;
        JsonObject message;
        try {
            message = JsonParser.parseString(line).getAsJsonObject();
        } catch (RuntimeException e) {
            LOG.debug("Ignoring non-JSON-object line from stdio MCP server: " + line);
            return null;
        }
        if (!message.has("method") && message.has("id") && matchesId(message, id)) {
            return message;
        }
        LOG.debug("Skipping unmatched message while waiting for id " + id + ": " + line);
        return null;
    }

    private static boolean matchesId(@NotNull JsonObject message, int id) {
        try {
            return message.get("id").getAsLong() == id;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Polls stdout until a line is available or the deadline passes, then reads that line.
     */
    @NotNull
    private String readResponseLine(@NotNull String method, int timeoutMs, long deadline) throws IOException {
        while (!stdout.ready()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new IOException("Read timeout after " + timeoutMs + "ms for method " + method);
            }
            pauseBeforeNextPoll();
        }
        String line = stdout.readLine();
        if (line == null) {
            throw new IOException("Process closed stdout unexpectedly");
        }
        return line;
    }

    private static void pauseBeforeNextPoll() throws IOException {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while reading response", e);
        }
    }

    private void sendJsonLine(@NotNull String json) throws IOException {
        stdin.write(json);
        stdin.write('\n');
        stdin.flush();
    }

    /**
     * Reads available lines from stderr (non-blocking) and logs them.
     * Prevents process deadlock when stderr buffer fills up.
     */
    private void drainStderr() {
        try {
            while (stderr.ready()) {
                String line = stderr.readLine();
                if (line != null) {
                    LOG.debug("[stdio-mcp stderr] " + line);
                }
            }
        } catch (IOException ignored) {
            // stderr is only drained for logging; a read failure means the process is gone, which the next request reports.
        }
    }
}
