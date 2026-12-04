package com.graphite.app.data.repository

import com.graphite.app.core.supabase.InkSerialization
import com.graphite.app.data.model.NotebookItem
import com.graphite.app.feature.workspace.model.InkPoint
import com.graphite.app.feature.workspace.model.InkStroke
import com.graphite.app.feature.workspace.model.InkToolType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GraphiteRepositoryConcurrencyTest {

    @Before
    fun setUp() {
        GraphiteRepository.clearAllDataForTesting()
        GraphiteRepository.setActiveUser("concurrency_test_user")
    }

    @Test
    fun concurrentNotebookWritesAndRemoteReconciliation_doNotThrow() {
        val seed = GraphiteRepository.createNotebook(title = "Exam Prep Notes")
        val workerCount = 4
        val iterations = 40
        val executor = Executors.newFixedThreadPool(workerCount)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(workerCount)
        val errorRef = AtomicReference<Throwable?>(null)

        repeat(workerCount) { threadIdx ->
            executor.submit {
                try {
                    startLatch.await(3, TimeUnit.SECONDS)
                    for (i in 0 until iterations) {
                        when (threadIdx % 4) {
                            0 -> GraphiteRepository.updateNotebookStrokes(
                                seed.id,
                                listOf(
                                    InkStroke(
                                        id = "s_${threadIdx}_$i",
                                        points = listOf(InkPoint(1f, 2f), InkPoint(3f, 4f)),
                                        baseWidth = 2f,
                                        toolType = InkToolType.PEN
                                    )
                                )
                            )
                            1 -> GraphiteRepository.reconcileRemoteNotes(
                                listOf(
                                    NotebookItem(
                                        id = "remote_$i",
                                        userId = "concurrency_test_user",
                                        title = "Remote $i",
                                        updatedAtMillis = System.currentTimeMillis()
                                    )
                                ),
                                targetUserId = "concurrency_test_user"
                            )
                            2 -> {
                                GraphiteRepository.getAllNotesForActiveUser()
                                GraphiteRepository.exportNotesAsJson()
                            }
                            else -> GraphiteRepository.cleanNotebookDuplicatesAndGhosts()
                        }
                    }
                } catch (t: Throwable) {
                    errorRef.compareAndSet(null, t)
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        startLatch.countDown()
        assertTrue(doneLatch.await(15, TimeUnit.SECONDS))
        executor.shutdownNow()

        val captured = errorRef.get()
        assertEquals("Unexpected concurrency failure: ${captured?.message}", null, captured)
    }

    @Test
    fun inkSerialization_malformedJsonReturnsEmptyListSafely() {
        assertTrue(InkSerialization.deserializeStrokes("{corrupt-json").isEmpty())
        assertTrue(InkSerialization.deserializeStrokes("").isEmpty())
    }
}
