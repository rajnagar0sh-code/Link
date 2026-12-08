package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.pdf.PdfDocumentInfo
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PdfRenderedPage
import com.example.foliodesk.platform.android.pdf.PdfViewerEngine
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 2.8.1 — Preview Worker Ownership and Final Concurrency Closure deterministic test suite.
 *
 * Complements Test A (shutdown boundary injection retained in [Phase28ReliabilityClosureRobolectricTest])
 * with deterministic barrier-synchronized tests for:
 * - Test B: Same-session replacement worker protected from an old worker's delayed `finally`.
 * - Test C: Old document worker completing/finalizing after document switch cannot clobber the
 *   new document's worker state, leaks zero stale bitmaps, and supports clean round-trip switching.
 * - Test D: Concurrent repeated viewport requests across worker transitions maintain single-worker
 *   concurrency, zero stranded pending requests, no unnecessary duplicate renders, and stale isolation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Phase281PreviewWorkerOwnershipRobolectricTest {

    private lateinit var context: Context
    private val trackedViewModels = mutableListOf<PdfViewerViewModel>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        trackedViewModels.forEach { runCatching { it.releaseForTest() } }
        trackedViewModels.clear()
    }

    private fun track(vm: PdfViewerViewModel): PdfViewerViewModel = vm.also { trackedViewModels.add(it) }

    // ---------------------------------------------------------------------------------------------
    // TEST B — SAME-SESSION REPLACEMENT WORKER PROTECTED FROM OLD WORKER FINALIZER
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testB_sameSessionReplacementWorkerRemainsIntactWhenOldWorkerFinalizerRuns() {
        assertEquals("Phase 3.2.2.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.2.2.1-dev", BrandIdentity.VERSION_LABEL)

        val uri = "file:///phase281_same_session_replacement.pdf"
        val engine = BarrierPdfViewerEngine(mapOf(uri to 12))
        val container = WorkspaceContainer(context)
        val vm = track(
            PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = uri,
                highResDebounceMs = 0L,
                viewerEngineOverride = engine
            )
        )
        waitForReady(vm, expectedUri = uri)

        // Wait for initial page 0 + prefetch to drain cleanly
        waitUntilCondition {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            val snap = vm.previewWorkerOwnershipSnapshotForTest()
            ready.pagePreviews[0] != null &&
                ready.renderingPageIndices.isEmpty() &&
                !snap.isPreviewWorkerRunning &&
                snap.activeWorkerGeneration == 0L
        }

        // Install deterministic barrier strictly AFTER old worker G1 relinquishes ownership
        // on empty queue and strictly BEFORE G1's `finally` block executes.
        val oldWorkerPausedBeforeFinally = CompletableDeferred<Pair<Long, Long>>()
        val allowOldWorkerFinally = CompletableDeferred<Unit>()
        val oldWorkerFinallyCompleted = CompletableDeferred<Unit>()
        val pausedOnce = AtomicInteger(0)

        vm.onPreviewWorkerAfterOwnershipReleasedBeforeFinallyForTest = { sessionId, workerGeneration ->
            if (pausedOnce.incrementAndGet() == 1) {
                oldWorkerPausedBeforeFinally.complete(sessionId to workerGeneration)
                allowOldWorkerFinally.await()
            }
        }
        vm.onPreviewWorkerFinallyCompletedForTest = { sessionId, workerGeneration ->
            if (oldWorkerPausedBeforeFinally.isCompleted) {
                val (oldSession, oldGen) = oldWorkerPausedBeforeFinally.getCompleted()
                if (sessionId == oldSession && workerGeneration == oldGen) {
                    oldWorkerFinallyCompleted.complete(Unit)
                }
            }
        }

        // 1. Start preview worker G1 on page 3 and let it transition into shutdown.
        vm.onVisiblePagesChanged(linkedSetOf(3), dominantPageIndex = 3)
        awaitDeferred(oldWorkerPausedBeforeFinally, label = "old worker G1 paused before finally")
        val (oldSessionId, oldWorkerGen) = oldWorkerPausedBeforeFinally.getCompleted()
        assertTrue("Old worker generation must be positive", oldWorkerGen > 0L)

        // Verify G1 rendered page 3 and relinquished ownership before its finally executes.
        val readyAfterG1 = vm.uiState.value as PdfViewerUiState.Ready
        assertNotNull("Page 3 must be rendered by worker G1 before shutdown", readyAfterG1.pagePreviews[3])
        assertFalse(readyAfterG1.pagePreviews[3]!!.bitmap.isRecycled)
        val snapAfterRelinquish = vm.previewWorkerOwnershipSnapshotForTest()
        assertFalse("Old worker must have relinquished running flag", snapAfterRelinquish.isPreviewWorkerRunning)
        assertEquals(0L, snapAfterRelinquish.activeWorkerGeneration)

        // 2. Arm a deterministic render barrier on page 7, inject page 7 in the SAME session so
        //    replacement worker G2 starts and holds inFlightPreviewPage == 7.
        val page7Gate = engine.installRenderGate(uri = uri, pageIndex = 7, nonCancellable = false)
        vm.onVisiblePagesChanged(linkedSetOf(7), dominantPageIndex = 7)
        awaitDeferred(page7Gate.entered, label = "replacement worker G2 entered renderPage(7)")

        val snapG2BeforeOldFinally = vm.previewWorkerOwnershipSnapshotForTest()
        assertEquals("Replacement worker must belong to the same document session", oldSessionId, snapG2BeforeOldFinally.documentSessionId)
        assertEquals("Replacement worker session must match active session", oldSessionId, snapG2BeforeOldFinally.activeWorkerSessionId)
        assertTrue(
            "Replacement worker generation (${snapG2BeforeOldFinally.activeWorkerGeneration}) must exceed old generation ($oldWorkerGen)",
            snapG2BeforeOldFinally.activeWorkerGeneration > oldWorkerGen
        )
        assertTrue("Replacement worker must be running", snapG2BeforeOldFinally.isPreviewWorkerRunning)
        assertEquals("Replacement worker must own inFlightPreviewPage == 7", 7, snapG2BeforeOldFinally.inFlightPreviewPage)
        assertTrue("Replacement worker must hold an active Job", snapG2BeforeOldFinally.hasActiveJob)
        assertNotEquals(0, snapG2BeforeOldFinally.previewJobIdentityHash)

        // 3. Release old worker G1 so its `finally` block executes while G2 is actively rendering page 7!
        allowOldWorkerFinally.complete(Unit)
        awaitDeferred(oldWorkerFinallyCompleted, label = "old worker G1 finally completed")

        // 4. Verify G2's state (active flag, generation, in-flight page, Job identity, UI rendering state)
        //    is 100% untouched by G1's finalizer.
        val snapG2AfterOldFinally = vm.previewWorkerOwnershipSnapshotForTest()
        assertEquals(snapG2BeforeOldFinally.activeWorkerSessionId, snapG2AfterOldFinally.activeWorkerSessionId)
        assertEquals(snapG2BeforeOldFinally.activeWorkerGeneration, snapG2AfterOldFinally.activeWorkerGeneration)
        assertTrue("Replacement worker must remain running after old worker finally", snapG2AfterOldFinally.isPreviewWorkerRunning)
        assertEquals("Replacement worker inFlightPreviewPage must remain 7", 7, snapG2AfterOldFinally.inFlightPreviewPage)
        assertTrue("Replacement worker Job must remain active", snapG2AfterOldFinally.hasActiveJob)
        assertEquals(
            "Replacement worker Job reference must be identical",
            snapG2BeforeOldFinally.previewJobIdentityHash,
            snapG2AfterOldFinally.previewJobIdentityHash
        )
        val uiMidRender = vm.uiState.value as PdfViewerUiState.Ready
        assertTrue("UI must still report page 7 as actively rendering", 7 in uiMidRender.renderingPageIndices)

        // 5. Release page 7 barrier and verify all requested pages finish rendering cleanly.
        page7Gate.releaseNow()
        waitUntilCondition {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            val diag = vm.renderDiagnostics()
            ready.pagePreviews[7]?.bitmap?.isRecycled == false &&
                ready.renderingPageIndices.isEmpty() &&
                diag.pendingRenderCount == 0 &&
                diag.activeRenderCount == 0
        }

        val finalReady = vm.uiState.value as PdfViewerUiState.Ready
        assertTrue("Page 3 must have completed rendering", engine.renderCountFor(uri, 3) >= 1)
        assertTrue("Page 7 must have completed rendering", engine.renderCountFor(uri, 7) >= 1)
        assertNotNull("Page 7 must be rendered and retained as current visible page", finalReady.pagePreviews[7])
        assertFalse(finalReady.pagePreviews[7]!!.bitmap.isRecycled)
        assertEquals("Single-worker invariant must hold", 1, engine.maxConcurrentPreviewWorkers.get())
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)
        assertEquals(0, vm.renderDiagnostics().pendingRenderCount)
    }

    // ---------------------------------------------------------------------------------------------
    // TEST C — OLD DOCUMENT WORKER VS NEW DOCUMENT WORKER + ROUND-TRIP SWITCH
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testC_oldDocumentWorkerCompletionAndFinalizerCannotClobberNewDocumentWorker() {
        val uriA = "file:///phase281_doc_a.pdf"
        val uriB = "file:///phase281_doc_b.pdf"
        val engine = BarrierPdfViewerEngine(mapOf(uriA to 5, uriB to 8))

        // Pause Doc A's worker G1 inside engine.renderPage(0) under NonCancellable so we can
        // deterministically force Doc A to return a stale bitmap and execute its `finally`
        // AFTER Doc B has already started its own worker G2 on the EXACT SAME pageIndex == 0!
        val docAPage0Gate = engine.installRenderGate(uri = uriA, pageIndex = 0, nonCancellable = true)

        val container = WorkspaceContainer(context)
        val vm = track(
            PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = uriA,
                highResDebounceMs = 0L,
                viewerEngineOverride = engine
            )
        )
        awaitDeferred(docAPage0Gate.entered, label = "Doc A worker G1 entered renderPage(0)")

        val snapA = vm.previewWorkerOwnershipSnapshotForTest()
        val sessionA = snapA.activeWorkerSessionId
        val genA = snapA.activeWorkerGeneration
        assertTrue(sessionA > 0L)
        assertTrue(genA > 0L)
        assertEquals(0, snapA.inFlightPreviewPage)

        val docAFinallyCompleted = CompletableDeferred<Unit>()
        vm.onPreviewWorkerFinallyCompletedForTest = { sessionId, workerGeneration ->
            if (sessionId == sessionA && workerGeneration == genA) {
                docAFinallyCompleted.complete(Unit)
            }
        }

        // Switch to Doc B and pause Doc B's worker G2 inside engine.renderPage(0)
        val docBPage0Gate = engine.installRenderGate(uri = uriB, pageIndex = 0, nonCancellable = false)
        vm.switchDocument(newDocumentId = null, newUriReference = uriB)
        awaitDeferred(docBPage0Gate.entered, label = "Doc B worker G2 entered renderPage(0)")

        val snapBBefore = vm.previewWorkerOwnershipSnapshotForTest()
        assertTrue("Doc B session must exceed Doc A session", snapBBefore.documentSessionId > sessionA)
        assertEquals(snapBBefore.documentSessionId, snapBBefore.activeWorkerSessionId)
        assertTrue("Doc B worker generation must exceed Doc A worker generation", snapBBefore.activeWorkerGeneration > genA)
        assertTrue("Doc B worker must be running", snapBBefore.isPreviewWorkerRunning)
        assertEquals("Doc B worker must have inFlightPreviewPage == 0", 0, snapBBefore.inFlightPreviewPage)
        assertTrue("Doc B worker must hold an active Job", snapBBefore.hasActiveJob)

        // Release Doc A's stale worker while Doc B's worker G2 is actively in-flight on page 0!
        docAPage0Gate.releaseNow()
        awaitDeferred(docAFinallyCompleted, label = "Doc A stale worker G1 completed and finalized")

        // Verify Doc B's worker state is 100% untouched (even for matching pageIndex == 0!)
        val snapBAfter = vm.previewWorkerOwnershipSnapshotForTest()
        assertEquals(snapBBefore.documentSessionId, snapBAfter.documentSessionId)
        assertEquals(snapBBefore.activeWorkerSessionId, snapBAfter.activeWorkerSessionId)
        assertEquals(snapBBefore.activeWorkerGeneration, snapBAfter.activeWorkerGeneration)
        assertTrue("Doc B worker must remain running", snapBAfter.isPreviewWorkerRunning)
        assertEquals("Doc B inFlightPreviewPage == 0 must NOT be cleared by Doc A worker", 0, snapBAfter.inFlightPreviewPage)
        assertTrue("Doc B Job must remain active", snapBAfter.hasActiveJob)
        assertEquals(snapBBefore.previewJobIdentityHash, snapBAfter.previewJobIdentityHash)

        val stateBMid = vm.uiState.value as PdfViewerUiState.Ready
        assertEquals(uriB, stateBMid.uriReference)
        assertEquals(8, stateBMid.pageCount)

        // Verify Doc A's stale bitmap produced after switch was immediately recycled
        val docABitmaps = engine.bitmapsForUri(uriA)
        assertEquals("Doc A should have produced exactly 1 stale bitmap", 1, docABitmaps.size)
        assertTrue("Doc A's stale bitmap must be recycled to prevent leaks", docABitmaps.first().isRecycled)

        // Release Doc B's page 0 render barrier and verify all Doc B pending requests complete cleanly
        docBPage0Gate.releaseNow()
        waitUntilCondition {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            val diag = vm.renderDiagnostics()
            ready.uriReference == uriB &&
                ready.pagePreviews[0]?.bitmap?.isRecycled == false &&
                ready.renderingPageIndices.isEmpty() &&
                diag.pendingRenderCount == 0 &&
                diag.activeRenderCount == 0
        }

        // Request additional visible pages on Doc B (pages 4, 5) and verify they complete cleanly
        vm.onVisiblePagesChanged(linkedSetOf(4, 5), dominantPageIndex = 4)
        waitUntilCondition {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            ready.uriReference == uriB &&
                ready.pagePreviews[4]?.bitmap?.isRecycled == false &&
                ready.pagePreviews[5]?.bitmap?.isRecycled == false &&
                ready.renderingPageIndices.isEmpty() &&
                vm.renderDiagnostics().pendingRenderCount == 0
        }
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)

        // Switch back to Doc A and verify normal rendering with a brand-new session & worker generation
        val sessionB = vm.previewWorkerOwnershipSnapshotForTest().documentSessionId
        vm.switchDocument(newDocumentId = null, newUriReference = uriA)
        waitUntilCondition {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            val diag = vm.renderDiagnostics()
            ready.uriReference == uriA &&
                ready.pageCount == 5 &&
                ready.pagePreviews[0]?.bitmap?.isRecycled == false &&
                ready.renderingPageIndices.isEmpty() &&
                diag.pendingRenderCount == 0 &&
                diag.activeRenderCount == 0
        }
        val stateABack = vm.uiState.value as PdfViewerUiState.Ready
        assertEquals(uriA, stateABack.uriReference)
        assertEquals(5, stateABack.pageCount)
        assertNotNull(stateABack.pagePreviews[0])
        assertFalse(stateABack.pagePreviews[0]!!.bitmap.isRecycled)
        assertTrue(vm.previewWorkerOwnershipSnapshotForTest().documentSessionId > sessionB)
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)
        assertEquals("Doc A never had >1 concurrent worker", 1, engine.maxConcurrentWorkersForUri(uriA))
        assertEquals("Doc B never had >1 concurrent worker", 1, engine.maxConcurrentWorkersForUri(uriB))
    }

    // ---------------------------------------------------------------------------------------------
    // TEST D — CONCURRENT REPEATED REQUESTS ACROSS WORKER TRANSITIONS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testD_concurrentRepeatedRequestsAcrossWorkerTransitionsMaintainSingleWorkerAndNoStranding() {
        val uriMain = "file:///phase281_burst_main.pdf"
        val uriSwitch = "file:///phase281_burst_switch.pdf"
        val engine = BarrierPdfViewerEngine(mapOf(uriMain to 20, uriSwitch to 6))
        val container = WorkspaceContainer(context)
        val vm = track(
            PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = uriMain,
                highResDebounceMs = 0L,
                viewerEngineOverride = engine
            )
        )
        waitForReady(vm, expectedUri = uriMain)

        // Wait for initial page 0 settle
        waitUntilCondition {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            ready.pagePreviews[0] != null && ready.renderingPageIndices.isEmpty()
        }

        // Inject deterministic overlapping requests at BOTH shutdown-preparation boundaries
        // AND post-relinquishment pre-finally boundaries!
        val prepareExitInjections = AtomicInteger(0)
        vm.onPreviewWorkerPreparingToExitForTest = {
            when (prepareExitInjections.incrementAndGet()) {
                1 -> vm.onVisiblePagesChanged(linkedSetOf(4, 5), dominantPageIndex = 4)
                2 -> vm.onVisiblePagesChanged(linkedSetOf(9, 10), dominantPageIndex = 10)
            }
        }

        val postRelinquishEntered = CompletableDeferred<Pair<Long, Long>>()
        val postRelinquishRelease = CompletableDeferred<Unit>()
        val postRelinquishFinallyDone = CompletableDeferred<Unit>()
        val postRelinquishCount = AtomicInteger(0)

        vm.onPreviewWorkerAfterOwnershipReleasedBeforeFinallyForTest = { sessionId, workerGeneration ->
            if (postRelinquishCount.incrementAndGet() == 1) {
                postRelinquishEntered.complete(sessionId to workerGeneration)
                postRelinquishRelease.await()
            }
        }
        vm.onPreviewWorkerFinallyCompletedForTest = { sessionId, workerGeneration ->
            if (postRelinquishEntered.isCompleted) {
                val (s, g) = postRelinquishEntered.getCompleted()
                if (sessionId == s && workerGeneration == g) {
                    postRelinquishFinallyDone.complete(Unit)
                }
            }
        }

        // Trigger chain: page 2 -> exit hook injects (4,5) -> exit hook injects (9,10) -> relinquishes & pauses
        vm.onVisiblePagesChanged(linkedSetOf(2), dominantPageIndex = 2)
        awaitDeferred(postRelinquishEntered, label = "worker reached post-relinquishment boundary")
        assertTrue("Both exit-preparation hook injections must have executed", prepareExitInjections.get() >= 2)

        // While the retiring worker is paused before `finally`, fire a rapid burst of repeated
        // viewport requests across pages 12..17 to exercise replacement startup + coalescing.
        val page16Gate = engine.installRenderGate(uri = uriMain, pageIndex = 16, nonCancellable = false)
        vm.onVisiblePagesChanged(linkedSetOf(12, 13), dominantPageIndex = 12)
        vm.onVisiblePagesChanged(linkedSetOf(12, 13), dominantPageIndex = 12)
        vm.onVisiblePagesChanged(linkedSetOf(15, 16, 17), dominantPageIndex = 16)
        vm.onVisiblePagesChanged(linkedSetOf(15, 16, 17), dominantPageIndex = 16)
        vm.onVisiblePagesChanged(linkedSetOf(15, 16, 17), dominantPageIndex = 16)

        awaitDeferred(page16Gate.entered, label = "replacement worker started rendering page 16")
        val snapDuringBurst = vm.previewWorkerOwnershipSnapshotForTest()
        assertTrue(snapDuringBurst.isPreviewWorkerRunning)
        assertEquals(16, snapDuringBurst.inFlightPreviewPage)

        // Release the retiring worker's finalizer while the burst replacement worker is active
        postRelinquishRelease.complete(Unit)
        awaitDeferred(postRelinquishFinallyDone, label = "retiring worker finalizer finished")

        // Confirm replacement worker still owns page 16 untouched, then release page 16
        val snapAfterRetiringFinally = vm.previewWorkerOwnershipSnapshotForTest()
        assertEquals(snapDuringBurst.activeWorkerGeneration, snapAfterRetiringFinally.activeWorkerGeneration)
        assertEquals(16, snapAfterRetiringFinally.inFlightPreviewPage)
        assertTrue(snapAfterRetiringFinally.isPreviewWorkerRunning)

        page16Gate.releaseNow()
        vm.onPreviewWorkerPreparingToExitForTest = null
        vm.onPreviewWorkerAfterOwnershipReleasedBeforeFinallyForTest = null

        waitUntilCondition {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            val diag = vm.renderDiagnostics()
            (15..17).all { idx -> ready.pagePreviews[idx]?.bitmap?.isRecycled == false } &&
                ready.renderingPageIndices.isEmpty() &&
                diag.pendingRenderCount == 0 &&
                diag.activeRenderCount == 0
        }

        // Verify single-worker invariant, zero stranding, and valid previews for all visible pages
        assertEquals("Max active preview workers must remain strictly 1", 1, engine.maxConcurrentPreviewWorkers.get())
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)
        assertEquals(0, vm.renderDiagnostics().pendingRenderCount)
        assertEquals(0, vm.renderDiagnostics().activeRenderCount)

        val settledReady = vm.uiState.value as PdfViewerUiState.Ready
        for (idx in 15..17) {
            assertNotNull("Visible page $idx must have a valid preview", settledReady.pagePreviews[idx])
            assertFalse("Visible page $idx bitmap must not be recycled", settledReady.pagePreviews[idx]!!.bitmap.isRecycled)
        }

        // Verify repeated identical viewport notifications for already-cached pages do NOT trigger duplicate renders
        val rendersBeforeRepeat = (15..17).associateWith { engine.renderCountFor(uriMain, it) }
        repeat(5) {
            vm.onVisiblePagesChanged(linkedSetOf(15, 16, 17), dominantPageIndex = 16)
            ShadowLooper.idleMainLooper()
        }
        val rendersAfterRepeat = (15..17).associateWith { engine.renderCountFor(uriMain, it) }
        assertEquals(
            "Already-cached visible pages must not undergo unnecessary duplicate renders",
            rendersBeforeRepeat,
            rendersAfterRepeat
        )

        // Verify stale results from uriMain cannot overwrite uriSwitch after a mid-render switch
        val staleGate = engine.installRenderGate(uri = uriMain, pageIndex = 19, nonCancellable = true)
        vm.onVisiblePagesChanged(linkedSetOf(19), dominantPageIndex = 19)
        awaitDeferred(staleGate.entered, label = "uriMain worker entered page 19")

        vm.switchDocument(newDocumentId = null, newUriReference = uriSwitch)
        waitUntilCondition {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            ready.uriReference == uriSwitch &&
                ready.pageCount == 6 &&
                ready.pagePreviews[0]?.bitmap?.isRecycled == false &&
                ready.renderingPageIndices.isEmpty()
        }

        // Release stale page 19 from uriMain after uriSwitch has already settled
        staleGate.releaseNow()
        waitUntilCondition {
            engine.bitmapsForUri(uriMain).lastOrNull()?.isRecycled == true
        }
        ShadowLooper.idleMainLooper()

        val stateFinal = vm.uiState.value as PdfViewerUiState.Ready
        assertEquals("Current document URI must remain uriSwitch", uriSwitch, stateFinal.uriReference)
        assertEquals("Current document pageCount must remain 6", 6, stateFinal.pageCount)
        assertFalse("Stale page 19 must not appear in uriSwitch previews", stateFinal.pagePreviews.containsKey(19))
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)
        assertEquals("uriSwitch never exceeded 1 concurrent worker", 1, engine.maxConcurrentWorkersForUri(uriSwitch))
    }

    // ---------------------------------------------------------------------------------------------
    // Deterministic Synchronization Helpers & Barrier Engine
    // ---------------------------------------------------------------------------------------------

    private fun waitForReady(vm: PdfViewerViewModel, expectedUri: String, timeoutMs: Long = 10_000L) {
        waitUntilCondition(timeoutMs) {
            val state = vm.uiState.value as? PdfViewerUiState.Ready
            state != null && state.uriReference == expectedUri
        }
    }

    private fun <T> awaitDeferred(deferred: CompletableDeferred<T>, label: String, timeoutMs: Long = 10_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (deferred.isCompleted) return
            Thread.sleep(10L)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out after ${timeoutMs}ms waiting for $label", deferred.isCompleted)
    }

    private fun waitUntilCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (predicate()) return
            Thread.sleep(10L)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out after ${timeoutMs}ms waiting for condition", predicate())
    }

    private class RenderGate(val nonCancellable: Boolean) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private val releaseLatch = java.util.concurrent.CountDownLatch(1)

        fun releaseNow() {
            releaseLatch.countDown()
            release.complete(Unit)
        }

        fun awaitReleaseBlocking() {
            releaseLatch.await()
        }
    }

    private class BarrierPdfViewerEngine(
        initialPageCounts: Map<String, Int>
    ) : PdfViewerEngine {
        private val pageCountsByUri = ConcurrentHashMap<String, Int>(initialPageCounts)
        private val currentUri = AtomicReference<String>("")
        private val renderGates = ConcurrentHashMap<Pair<String, Int>, RenderGate>()
        private val activePreviewWorkers = AtomicInteger(0)
        val maxConcurrentPreviewWorkers = AtomicInteger(0)
        private val activeWorkersByUri = ConcurrentHashMap<String, AtomicInteger>()
        private val maxWorkersByUri = ConcurrentHashMap<String, AtomicInteger>()
        private val renderCounts = ConcurrentHashMap<Pair<String, Int>, AtomicInteger>()
        private val createdBitmapsByUri = ConcurrentHashMap<String, CopyOnWriteArrayList<Bitmap>>()
        private val ioExecutor = java.util.concurrent.Executors.newCachedThreadPool()

        fun installRenderGate(uri: String, pageIndex: Int, nonCancellable: Boolean): RenderGate {
            val gate = RenderGate(nonCancellable = nonCancellable)
            renderGates[uri to pageIndex] = gate
            return gate
        }

        fun renderCountFor(uri: String, pageIndex: Int): Int =
            renderCounts[uri to pageIndex]?.get() ?: 0

        fun maxConcurrentWorkersForUri(uri: String): Int =
            maxWorkersByUri[uri]?.get() ?: 0

        fun bitmapsForUri(uri: String): List<Bitmap> =
            createdBitmapsByUri[uri]?.toList().orEmpty()

        override suspend fun open(uriReference: String): PdfOpenResult = withContext(Dispatchers.IO) {
            currentUri.set(uriReference)
            val count = pageCountsByUri[uriReference] ?: 4
            PdfOpenResult.Opened(PdfDocumentInfo(uriReference, count))
        }

        override suspend fun getPageGeometries(): Result<List<PdfPageGeometry>> = withContext(Dispatchers.IO) {
            val count = pageCountsByUri[currentUri.get()] ?: 4
            Result.success(
                List(count) { idx ->
                    PdfPageGeometry(pageIndex = idx, widthPoints = 595, heightPoints = 842)
                }
            )
        }

        override suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Result<PdfRenderedPage> {
            val uri = currentUri.get()
            val gate = renderGates.remove(uri to pageIndex)
            if (gate != null && gate.nonCancellable) {
                return kotlin.coroutines.suspendCoroutine { cont ->
                    ioExecutor.execute {
                        val globalConcurrent = activePreviewWorkers.incrementAndGet()
                        maxConcurrentPreviewWorkers.updateAndGet { maxOf(it, globalConcurrent) }
                        val perUriActive = activeWorkersByUri.computeIfAbsent(uri) { AtomicInteger(0) }.incrementAndGet()
                        maxWorkersByUri.computeIfAbsent(uri) { AtomicInteger(0) }.updateAndGet { maxOf(it, perUriActive) }
                        try {
                            renderCounts.computeIfAbsent(uri to pageIndex) { AtomicInteger(0) }.incrementAndGet()
                            gate.entered.complete(Unit)
                            gate.awaitReleaseBlocking()
                            val result = createRenderedPage(uri, pageIndex, targetWidthPx)
                            cont.resumeWith(kotlin.Result.success(result))
                        } finally {
                            activeWorkersByUri[uri]?.decrementAndGet()
                            activePreviewWorkers.decrementAndGet()
                        }
                    }
                }
            }
            return withContext(Dispatchers.IO) {
                val globalConcurrent = activePreviewWorkers.incrementAndGet()
                maxConcurrentPreviewWorkers.updateAndGet { maxOf(it, globalConcurrent) }
                val perUriActive = activeWorkersByUri.computeIfAbsent(uri) { AtomicInteger(0) }.incrementAndGet()
                maxWorkersByUri.computeIfAbsent(uri) { AtomicInteger(0) }.updateAndGet { maxOf(it, perUriActive) }
                try {
                    renderCounts.computeIfAbsent(uri to pageIndex) { AtomicInteger(0) }.incrementAndGet()
                    if (gate != null) {
                        gate.entered.complete(Unit)
                        gate.release.await()
                    }
                    createRenderedPage(uri, pageIndex, targetWidthPx)
                } finally {
                    activeWorkersByUri[uri]?.decrementAndGet()
                    activePreviewWorkers.decrementAndGet()
                }
            }
        }

        private fun createRenderedPage(uri: String, pageIndex: Int, targetWidthPx: Int): Result<PdfRenderedPage> {
            val w = targetWidthPx.coerceIn(120, 1600)
            val h = ((w.toLong() * 842L) / 595L).toInt().coerceIn(120, 2400)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            val paint = Paint().apply {
                color = Color.DKGRAY
                textSize = 20f
            }
            canvas.drawText("$uri#P${pageIndex + 1}", 16f, 40f, paint)
            createdBitmapsByUri.computeIfAbsent(uri) { CopyOnWriteArrayList() }.add(bmp)
            return Result.success(
                PdfRenderedPage(
                    pageIndex = pageIndex,
                    bitmap = bmp,
                    pageWidthPoints = 595,
                    pageHeightPoints = 842
                )
            )
        }

        override val supportsRegionTileRendering: Boolean = true

        override suspend fun renderTile(
            pageIndex: Int,
            normalizedRect: OcrBoundingBox,
            tileWidthPx: Int,
            tileHeightPx: Int,
            fullPageWidthPx: Int,
            fullPageHeightPx: Int
        ): Result<Bitmap> = withContext(Dispatchers.IO) {
            val bmp = Bitmap.createBitmap(
                tileWidthPx.coerceIn(64, 256),
                tileHeightPx.coerceIn(64, 256),
                Bitmap.Config.ARGB_8888
            )
            bmp.eraseColor(Color.WHITE)
            Result.success(bmp)
        }

        override suspend fun close() {}
    }
}
