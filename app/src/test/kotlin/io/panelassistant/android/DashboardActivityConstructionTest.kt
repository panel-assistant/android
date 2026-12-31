package io.panelassistant.android

import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Test

/**
 * The activity hands its parts to each other as its fields initialise, in the order they are declared. A part
 * declared after one that keeps it is still null there: the compiler allows it, and the dashboard then fails to
 * open at all. Every other test fills those fields itself, so only the real constructor shows it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardActivityConstructionTest {
    @Test fun everyPartIsBuiltBeforeThePartThatKeepsIt() {
        Dispatchers.setMain(StandardTestDispatcher())
        ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
            override fun executeOnDiskIO(runnable: Runnable) = error("not expected while the activity is built")
            override fun postToMainThread(runnable: Runnable) = error("not expected while the activity is built")
            override fun isMainThread() = true
        })
        try {
            DashboardActivity()
        } finally {
            ArchTaskExecutor.getInstance().setDelegate(null)
            Dispatchers.resetMain()
        }
    }
}
