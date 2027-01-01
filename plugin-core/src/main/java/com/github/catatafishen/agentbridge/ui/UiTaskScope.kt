package com.github.catatafishen.agentbridge.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Condition
import com.intellij.openapi.util.Disposer
import java.util.concurrent.Future

/**
 * Runs the deferred work of a UI component while its [owner] is alive, and drops it once the owner is disposed.
 *
 * Work queued with a plain `invokeLater` still runs after its component is gone. Unloading the plugin for an update
 * makes that certain: the unload occupies the EDT, so whatever is queued meanwhile runs when the new version is
 * already loaded. A service that the old code then looks up is the new version's, which fails with a
 * `ClassCastException`, and the platform remembers the lookup under the old class, which keeps the old version in
 * memory and makes the update ask for an IDE restart.
 */
internal class UiTaskScope(owner: Disposable) {

    private val lifetime = Disposer.newCheckedDisposable(owner)
    private val expired = Condition<Any?> { lifetime.isDisposed }

    /** Runs [task] on the EDT, unless the owner is disposed by then. */
    fun invokeLater(task: Runnable) {
        ApplicationManager.getApplication().invokeLater(task, expired)
    }

    /** Runs [task] on a pooled thread, unless the owner is disposed by the time it starts. */
    fun executeOnPooledThread(task: Runnable): Future<*> =
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!lifetime.isDisposed) task.run()
        }
}
