package com.github.catatafishen.agentbridge.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Runs on the EDT, so a queued task cannot start before the test dispatches it. */
class UiTaskScopeTest : BasePlatformTestCase() {

    private val owner = Disposer.newDisposable("UiTaskScopeTest owner")
    private val runs = AtomicInteger()

    override fun tearDown() {
        try {
            Disposer.dispose(owner)
        } finally {
            super.tearDown()
        }
    }

    fun `test queued task runs while the owner is alive`() {
        UiTaskScope(owner).invokeLater { runs.incrementAndGet() }

        assertEquals("must not run within the current event", 0, runs.get())
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(1, runs.get())
    }

    fun `test queued task is dropped when the owner is disposed before it runs`() {
        UiTaskScope(owner).invokeLater { runs.incrementAndGet() }

        Disposer.dispose(owner)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals(0, runs.get())
    }

    fun `test task queued after the owner is disposed is dropped`() {
        val tasks = UiTaskScope(owner)
        Disposer.dispose(owner)

        tasks.invokeLater { runs.incrementAndGet() }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals(0, runs.get())
    }

    fun `test pooled task runs only while the owner is alive`() {
        val tasks = UiTaskScope(owner)

        tasks.executeOnPooledThread { runs.incrementAndGet() }.get(10, TimeUnit.SECONDS)
        assertEquals(1, runs.get())

        Disposer.dispose(owner)
        tasks.executeOnPooledThread { runs.incrementAndGet() }.get(10, TimeUnit.SECONDS)
        assertEquals(1, runs.get())
    }
}
