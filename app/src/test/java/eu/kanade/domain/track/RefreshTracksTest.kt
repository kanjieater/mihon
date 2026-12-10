package eu.kanade.domain.track

import eu.kanade.domain.track.interactor.RefreshTracks
import eu.kanade.domain.track.interactor.SyncChapterProgressWithTrack
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.UpsertTrack
import java.util.concurrent.atomic.AtomicInteger

class RefreshTracksTest {
    private val getTracks = mockk<GetTracks>()
    private val refreshTracks = RefreshTracks(
        getTracks,
        mockk<TrackerManager>(),
        mockk<UpsertTrack>(),
        mockk<SyncChapterProgressWithTrack>(),
    )

    @Test
    fun `automatic refresh is throttled but manual refresh bypasses it`() = runBlocking {
        coEvery { getTracks.await(1L) } returns emptyList()
        refreshTracks.awaitPageTrackersIfStale(1L)
        refreshTracks.awaitPageTrackersIfStale(1L)
        refreshTracks.await(1L)
        refreshTracks.awaitPageTrackersIfStale(1L)
        coVerify(exactly = 2) { getTracks.await(1L) }
    }

    @Test
    fun `same-series refresh waits for an in-flight pull`() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { getTracks.await(1L) } coAnswers {
                started.complete(Unit)
                release.await()
                emptyList()
            }
            val automatic = async { refreshTracks.awaitPageTrackersIfStale(1L) }
            started.await()
            val duplicate = async(start = CoroutineStart.UNDISPATCHED) {
                refreshTracks.awaitPageTrackersIfStale(1L)
            }
            assertFalse(duplicate.isCompleted)
            release.complete(Unit)
            automatic.await()
            duplicate.await()
            coVerify(exactly = 1) { getTracks.await(1L) }
        }
    }

    @Test
    fun `different series refresh without blocking each other`() = runBlocking {
        withTimeout(5000) {
            val startedFirst = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            coEvery { getTracks.await(1L) } coAnswers {
                startedFirst.complete(Unit)
                releaseFirst.await()
                emptyList()
            }
            coEvery { getTracks.await(2L) } returns emptyList()

            val first = async { refreshTracks.awaitPageTrackersIfStale(1L) }
            startedFirst.await()

            // Must complete while manga 1 is still in flight.
            refreshTracks.awaitPageTrackersIfStale(2L)

            releaseFirst.complete(Unit)
            first.await()
            coVerify(exactly = 1) { getTracks.await(1L) }
            coVerify(exactly = 1) { getTracks.await(2L) }
        }
    }

    @Test
    fun `prefetch skips fresh series, deduplicates ids, and enforces max concurrency`() = runBlocking {
        withTimeout(5000) {
            val active = AtomicInteger(0)
            val maxObserved = AtomicInteger(0)
            coEvery { getTracks.await(1L) } returns emptyList()
            coEvery { getTracks.await(match { it != 1L }) } coAnswers {
                val now = active.incrementAndGet()
                maxObserved.accumulateAndGet(now, ::maxOf)
                delay(50)
                active.decrementAndGet()
                emptyList()
            }

            refreshTracks.awaitPageTrackersIfStale(1L)
            refreshTracks.prefetchPageTrackers(listOf(1L, 2L, 2L, 3L, 4L, 5L), maxConcurrency = 2)

            assertTrue(maxObserved.get() <= 2)
            coVerify(exactly = 1) { getTracks.await(1L) }
            coVerify(exactly = 1) { getTracks.await(2L) }
            coVerify(exactly = 1) { getTracks.await(3L) }
            coVerify(exactly = 1) { getTracks.await(4L) }
            coVerify(exactly = 1) { getTracks.await(5L) }
        }
    }

    @Test
    fun `prefetch and awaitAll isolate getTracks errors and do not cache failed pulls`() = runBlocking {
        withTimeout(5000) {
            coEvery { getTracks.await(1L) } throws RuntimeException("db failure")
            coEvery { getTracks.await(2L) } returns emptyList()

            refreshTracks.prefetchPageTrackers(listOf(1L, 2L), maxConcurrency = 2)
            refreshTracks.awaitAll(listOf(1L, 2L), maxConcurrency = 2)

            coEvery { getTracks.await(1L) } returns emptyList()
            val retryResult = refreshTracks.awaitPageTrackersIfStale(1L)
            assertEquals(emptyList<Any>(), retryResult.failures)
            coVerify(exactly = 3) { getTracks.await(1L) }
            coVerify(exactly = 2) { getTracks.await(2L) }
        }
    }

    @Test
    fun `cancelled pulls are not cached as successful`() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { getTracks.await(1L) } coAnswers {
                started.complete(Unit)
                release.await()
                emptyList()
            }
            val automatic = async { refreshTracks.awaitPageTrackersIfStale(1L) }
            started.await()
            automatic.cancelAndJoin()
            coEvery { getTracks.await(1L) } returns emptyList()
            refreshTracks.awaitPageTrackersIfStale(1L)
            coVerify(exactly = 2) { getTracks.await(1L) }
        }
    }
}
