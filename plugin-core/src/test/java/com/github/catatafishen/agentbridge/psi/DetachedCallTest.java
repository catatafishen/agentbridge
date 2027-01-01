package com.github.catatafishen.agentbridge.psi;

import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.util.Arrays;
import java.util.List;
import java.util.MissingResourceException;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * JDK methods stand in for platform methods here: each one creates an exception, whose stack trace shows who was on
 * the call stack. An IDE component that records where it was created keeps exactly these classes in memory.
 */
public class DetachedCallTest extends BasePlatformTestCase {

    private static final String PLUGIN_PACKAGE = "com.github.catatafishen";

    /**
     * The test has to stay off the EDT, or it would itself be on the stack of every call it waits for.
     */
    @Override
    protected boolean runInDispatchThread() {
        return false;
    }

    public void testRunLeavesNoPluginFrame() {
        Optional<Object> nothing = Optional.empty();

        Throwable trace = failureOf(() -> DetachedCall.run(getProject(), nothing::orElseThrow));

        assertInstanceOf(trace, NoSuchElementException.class);
        assertEmpty(pluginFrames(trace));
    }

    public void testAcceptWithOneArgumentLeavesNoPluginFrame() {
        Throwable trace = failureOf(() -> DetachedCall.accept(getProject(), Objects::requireNonNull, null));

        assertInstanceOf(trace, NullPointerException.class);
        assertEmpty(pluginFrames(trace));
    }

    public void testAcceptWithTwoArgumentsLeavesNoPluginFrame() {
        Throwable trace = failureOf(() -> DetachedCall.accept(getProject(), Objects::checkIndex, 7, 3));

        assertInstanceOf(trace, IndexOutOfBoundsException.class);
        assertTrue(trace.getMessage(), trace.getMessage().contains("7") && trace.getMessage().contains("3"));
        assertEmpty(pluginFrames(trace));
    }

    public void testAcceptWithThreeArgumentsLeavesNoPluginFrame() {
        Throwable trace = failureOf(() -> DetachedCall.accept(getProject(), Objects::checkFromToIndex, 2, 9, 4));

        assertInstanceOf(trace, IndexOutOfBoundsException.class);
        assertEquals("Range [2, 9) out of bounds for length 4", trace.getMessage());
        assertEmpty(pluginFrames(trace));
    }

    public void testCallWithTwoArgumentsReturnsTheResultAndLeavesNoPluginFrame() throws Exception {
        Throwable cause = new IllegalArgumentException("cause");

        IllegalStateException created = onEdt(
            () -> DetachedCall.call(getProject(), IllegalStateException::new, "message", cause))
            .get(10, TimeUnit.SECONDS);

        assertEquals("message", created.getMessage());
        assertSame(cause, created.getCause());
        assertEmpty(pluginFrames(created));
    }

    public void testCallWithThreeArgumentsReturnsTheResultAndLeavesNoPluginFrame() throws Exception {
        MissingResourceException created = onEdt(
            () -> DetachedCall.call(getProject(), MissingResourceException::new, "message", "class", "key"))
            .get(10, TimeUnit.SECONDS);

        assertEquals("message", created.getMessage());
        assertEquals("class", created.getClassName());
        assertEquals("key", created.getKey());
        assertEmpty(pluginFrames(created));
    }

    /**
     * Shows that the other tests can fail, and why callers must not pass a lambda.
     */
    public void testALambdaStaysOnTheStack() throws Exception {
        AtomicReference<Throwable> trace = new AtomicReference<>();

        onEdt(() -> DetachedCall.run(getProject(), () -> trace.set(new Throwable()))).get(10, TimeUnit.SECONDS);

        assertNotEmpty(pluginFrames(trace.get()));
    }

    public void testTheCallWaitsForTheCurrentEventToEnd() throws Exception {
        CompletableFuture<Boolean> doneWithinTheSameEvent = new CompletableFuture<>();

        CompletableFuture<Void> call = onEdt(() -> {
            CompletableFuture<Void> queued = DetachedCall.run(getProject(), Thread::yield);
            doneWithinTheSameEvent.complete(queued.isDone());
            return queued;
        });

        call.get(10, TimeUnit.SECONDS);
        assertFalse(doneWithinTheSameEvent.get(10, TimeUnit.SECONDS));
    }

    /**
     * Opening an editor needs read access, and since 2025.3 an EDT event does not have it just for being on the EDT.
     */
    public void testThePlatformMethodAndItsFollowUpHaveReadAccess() throws Exception {
        Application application = ApplicationManager.getApplication();
        CompletableFuture<Boolean> followUpHasAccess = new CompletableFuture<>();

        CompletableFuture<Void> call = onEdt(() -> {
            CompletableFuture<Void> queued = DetachedCall.run(getProject(), application::assertReadAccessAllowed);
            DetachedCall.then(queued, done -> followUpHasAccess.complete(application.isReadAccessAllowed()));
            return queued;
        });

        call.get(10, TimeUnit.SECONDS);
        assertTrue(followUpHasAccess.get(10, TimeUnit.SECONDS));
    }

    public void testFollowUpReceivesTheResultOnTheEdt() throws Exception {
        CompletableFuture<String> received = new CompletableFuture<>();

        onEdt(() -> {
            CompletableFuture<String> call = DetachedCall.call(getProject(), String::concat, "a", "b");
            DetachedCall.then(call, result ->
                received.complete(ApplicationManager.getApplication().isDispatchThread() ? result : "not on the EDT"));
            return call;
        });

        assertEquals("ab", received.get(10, TimeUnit.SECONDS));
    }

    public void testFollowUpIsSkippedWhenTheCallFails() {
        AtomicReference<Object> received = new AtomicReference<>();

        Throwable failure = failureOf(() -> {
            CompletableFuture<Void> call = DetachedCall.accept(getProject(), Objects::requireNonNull, null);
            DetachedCall.then(call, result -> received.set("called"));
            return call;
        });

        assertInstanceOf(failure, NullPointerException.class);
        assertNull(received.get());
    }

    public void testCauseUnwrapsOnlyTheWrapperOfTheFuture() {
        IllegalStateException failure = new IllegalStateException("failure", new IllegalArgumentException());

        assertSame(failure, DetachedCall.cause(new CompletionException(failure)));
        assertSame(failure, DetachedCall.cause(failure));
    }

    /**
     * Returns a copy for the test to wait on, made before the call can run. A thread blocked in
     * {@link CompletableFuture#get()} helps to run the follow-ups of that same future, so waiting on the original
     * would now and then run them on the test thread instead of the EDT.
     */
    private static <T> CompletableFuture<T> onEdt(Supplier<CompletableFuture<T>> call) {
        AtomicReference<CompletableFuture<T>> future = new AtomicReference<>();
        ApplicationManager.getApplication().invokeAndWait(() -> future.set(call.get().copy()));
        return future.get();
    }

    private static <T> Throwable failureOf(Supplier<CompletableFuture<T>> call) {
        Throwable failure = onEdt(call)
            .orTimeout(10, TimeUnit.SECONDS)
            .handle((result, thrown) -> thrown)
            .join();
        assertNotNull("The call was expected to fail", failure);
        return DetachedCall.cause(failure);
    }

    private static List<String> pluginFrames(Throwable trace) {
        return Arrays.stream(trace.getStackTrace())
            .map(StackTraceElement::toString)
            .filter(frame -> frame.contains(PLUGIN_PACKAGE))
            .toList();
    }
}
