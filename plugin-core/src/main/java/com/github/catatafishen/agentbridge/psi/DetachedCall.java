package com.github.catatafishen.agentbridge.psi;

import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.ControlFlowException;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.LambdaConversionException;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Calls a platform method on the EDT without any class of this plugin on the call stack.
 *
 * <p><b>Why:</b> many platform objects record where they were created in a {@link Throwable} they keep for life:
 * action toolbars, editors, tool window headers, VCS log tabs. A {@code Throwable} keeps the classes of its stack
 * frames alive, so an editor tab opened from a plugin method holds this plugin's class loader until the tab is
 * closed. The plugin then cannot be unloaded, and an update needs an IDE restart.
 *
 * <p><b>How:</b> the JVM leaves the class generated for a <em>method reference</em> out of stack traces. Called
 * through {@link CompletableFuture} from a fresh EDT event, a reference to a platform method therefore leaves only
 * JDK and platform frames.
 *
 * <p><b>Rules for callers:</b>
 * <ul>
 *   <li>Pass a reference to the platform method itself ({@code manager::openFile}). A lambda
 *       ({@code () -> manager.openFile(file)}) compiles to a method of the calling class, which is then on the
 *       stack, and a reference to a varargs method is turned into a lambda by the compiler.</li>
 *   <li>Call from the EDT. The call is queued behind the current event, so follow-up work attached to the returned
 *       future before that event ends also runs on the EDT, right after the call.</li>
 *   <li>Failures of the platform method are logged here and complete the future exceptionally. Attach follow-up
 *       work with {@link #then}, or handle its failure yourself. The future never completes when the project is
 *       closed first.</li>
 *   <li>Do not block on the returned future when it has follow-up work: the waiting thread may then run that work
 *       itself, off the EDT. Block on a future of your own that the follow-up work completes.</li>
 * </ul>
 *
 * <p>{@link DetachedUi} has the calls the plugin needs most.
 */
public final class DetachedCall {

    private static final Logger LOG = Logger.getInstance(DetachedCall.class);

    /**
     * A platform method with three arguments and a result.
     */
    @FunctionalInterface
    public interface Call3<A, B, C, R> {
        R apply(A first, B second, C third);
    }

    /**
     * A platform method with three arguments and no result.
     */
    @FunctionalInterface
    public interface Action3<A, B, C> {
        void accept(A first, B second, C third);
    }

    private static final MethodHandle BIND_CALL = binder(Supplier.class, "get", Call3.class, "apply", Object.class);
    private static final MethodHandle BIND_ACTION = binder(Runnable.class, "run", Action3.class, "accept", void.class);

    private DetachedCall() {
    }

    public static @NotNull CompletableFuture<Void> run(@NotNull Project project, @NotNull Runnable method) {
        return logged(CompletableFuture.runAsync(method, edt(project)));
    }

    public static <A> @NotNull CompletableFuture<Void> accept(
        @NotNull Project project, @NotNull Consumer<? super A> method, @Nullable A argument) {
        return logged(CompletableFuture.completedFuture(argument).thenAcceptAsync(method, edt(project)));
    }

    public static <A, B> @NotNull CompletableFuture<Void> accept(
        @NotNull Project project, @NotNull BiConsumer<? super A, ? super B> method, A first, B second) {
        return logged(CompletableFuture.completedFuture(first)
            .thenAcceptBothAsync(CompletableFuture.completedFuture(second), method, edt(project)));
    }

    public static <A, B, C> @NotNull CompletableFuture<Void> accept(
        @NotNull Project project, @NotNull Action3<A, B, C> method, A first, B second, C third) {
        return run(project, (Runnable) bind(BIND_ACTION, method, first, second, third));
    }

    public static <A, B, R> @NotNull CompletableFuture<R> call(
        @NotNull Project project, @NotNull BiFunction<? super A, ? super B, ? extends R> method, A first, B second) {
        return logged(CompletableFuture.completedFuture(first)
            .thenCombineAsync(CompletableFuture.completedFuture(second), method, edt(project)));
    }

    @SuppressWarnings("unchecked") // BIND_CALL returns a Supplier of whatever the given method returns
    public static <A, B, C, R> @NotNull CompletableFuture<R> call(
        @NotNull Project project, @NotNull Call3<A, B, C, R> method, A first, B second, C third) {
        Supplier<R> bound = (Supplier<R>) bind(BIND_CALL, method, first, second, third);
        return logged(CompletableFuture.supplyAsync(bound, edt(project)));
    }

    /**
     * Runs each command in an EDT event of its own, also when called on the EDT: a command that ran right away would
     * have the caller on its stack. Uses the same modality as {@link EdtUtil#invokeLater}.
     *
     * <p>{@link Application#invokeLater} also gives the command the read access that opening an editor needs. Mouse
     * and key listeners do not have it since 2025.3.
     */
    private static @NotNull Executor edt(@NotNull Project project) {
        Application application = ApplicationManager.getApplication();
        ModalityState modality = ModalityState.defaultModalityState();
        return command -> application.invokeLater(command, modality, project.getDisposed());
    }

    private static <R> @NotNull CompletableFuture<R> logged(@NotNull CompletableFuture<R> call) {
        call.whenComplete((result, failure) -> {
            if (failure == null) return;
            Throwable cause = cause(failure);
            if (!(cause instanceof ControlFlowException)) LOG.warn("Platform call failed", cause);
        });
        return call;
    }

    /**
     * Runs {@code followUp} with the result of a successful call. Use this instead of
     * {@link CompletableFuture#thenAccept} when nothing else looks at the outcome: it logs a failure of the follow-up
     * work, which the future would swallow.
     */
    public static <R> void then(@NotNull CompletableFuture<R> call, @NotNull Consumer<? super R> followUp) {
        call.thenAccept(result -> {
            try {
                followUp.accept(result);
            } catch (RuntimeException e) {
                if (e instanceof ControlFlowException) throw e;
                LOG.error("Follow-up of a platform call failed", e);
            }
        });
    }

    /**
     * The exception thrown by the platform method, given the one a follow-up of its future receives.
     */
    public static @NotNull Throwable cause(@NotNull Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    private static @NotNull Object bind(
        @NotNull MethodHandle binder, @NotNull Object method, Object first, Object second, Object third) {
        try {
            return binder.invoke(method, first, second, third);
        } catch (Throwable e) { // MethodHandle.invoke declares Throwable; creating the generated object cannot fail
            throw new IllegalStateException("Could not bind the arguments of a platform call", e);
        }
    }

    /**
     * Creates {@code (method, a, b, c) -> target}, where calling the target calls {@code method} with the three
     * arguments. This is what the compiler generates for {@code () -> method.apply(a, b, c)}, minus the visible
     * method of this class that holds the lambda body. The JDK has no function type with three arguments to do this
     * with.
     */
    private static @NotNull MethodHandle binder(
        @NotNull Class<?> target, @NotNull String targetMethod,
        @NotNull Class<?> call, @NotNull String callMethod, @NotNull Class<?> result) {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodType noArguments = MethodType.methodType(result);
        try {
            MethodHandle body = lookup.findVirtual(
                call, callMethod, MethodType.methodType(result, Object.class, Object.class, Object.class));
            MethodType captures = MethodType.methodType(
                target, call, Object.class, Object.class, Object.class);
            return LambdaMetafactory.metafactory(lookup, targetMethod, captures, noArguments, body, noArguments)
                .getTarget();
        } catch (ReflectiveOperationException | LambdaConversionException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
