/*
 * Copyright (c) 2026. Adventech <info@adventech.io>
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NON-INFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package ss.resources.impl.sync

import app.ss.storage.test.FakeUserInputDao
import io.adventech.blockkit.model.input.Highlight
import io.adventech.blockkit.model.input.HighlightColor
import io.adventech.blockkit.model.input.PDFAuxAnnotations
import io.adventech.blockkit.model.input.Underline
import io.adventech.blockkit.model.input.UserInput
import io.adventech.blockkit.model.input.UserInputRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import ss.foundation.android.connectivity.FakeConnectivityHelper
import ss.foundation.coroutines.test.TestDispatcherProvider
import ss.lessons.api.ResourcesApi
import ss.libraries.storage.api.entity.UserInputEntity
import ss.misc.DeviceHelper
import ss.resources.impl.ext.localId
import ss.resources.impl.ext.toInput
import ss.resources.impl.ext.toRequestOrNull
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class UserInputSyncTest {

    @Test
    fun `stale GET completing after an edit cannot replace the newer local input`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = mockk<ResourcesApi>()
        val dao = FakeUserInputDao()
        val clock = FakeDeviceHelper(NEW_TIMESTAMP)
        val sync = userInputSync(api, dao, clock, dispatcher)
        val localId = NEW_REQUEST.localId(DOCUMENT_ID)
        val staleInput = UserInput.Question(
            blockId = BLOCK_ID,
            id = REMOTE_ID,
            timestamp = OLD_TIMESTAMP,
            answer = "old remote answer",
        )
        dao.insertItem(
            UserInputEntity(
                localId = localId,
                id = REMOTE_ID,
                documentId = DOCUMENT_ID,
                input = staleInput,
                timestamp = OLD_TIMESTAMP,
            )
        )
        val getStarted = CompletableDeferred<Unit>()
        val getResult = CompletableDeferred<List<UserInput>>()
        coEvery { api.userInput(DOCUMENT_ID) } coAnswers {
            getStarted.complete(Unit)
            Response.success(getResult.await())
        }
        coEvery { api.saveUserInput(any(), any(), any(), any()) } returns Unit

        sync.sync(DOCUMENT_ID)
        runCurrent()
        getStarted.await()

        sync.save(DOCUMENT_ID, NEW_REQUEST)
        runCurrent()
        getResult.complete(listOf(staleInput))
        advanceUntilIdle()

        val stored = dao.getInput(localId)
        assertEquals(NEW_TIMESTAMP, stored?.timestamp)
        assertEquals(NEW_REQUEST, (stored?.input as UserInput.Question).toRequest())
        assertNotNull(dao.getOutbox(localId))
    }

    @Test
    fun `failed POST survives coordinator restart and retries without changing the wire request`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = mockk<ResourcesApi>()
        val dao = FakeUserInputDao()
        val clock = FakeDeviceHelper(NEW_TIMESTAMP)
        val firstCoordinator = userInputSync(api, dao, clock, dispatcher)
        val localId = NEW_REQUEST.localId(DOCUMENT_ID)
        coEvery { api.saveUserInput(any(), any(), any(), any()) } throws IOException("offline")

        firstCoordinator.save(DOCUMENT_ID, NEW_REQUEST)
        advanceUntilIdle()

        val pending = dao.getOutbox(localId)
        assertNotNull(pending)
        assertEquals(NEW_REQUEST, pending?.input)
        assertEquals(NEW_TIMESTAMP, pending?.revision)
        assertFalse(pending?.uploaded == true)

        coEvery { api.userInput(DOCUMENT_ID) } returns Response.success(emptyList())
        coEvery { api.saveUserInput(any(), any(), any(), any()) } returns Unit
        val restartedCoordinator = userInputSync(api, dao, clock, dispatcher)
        restartedCoordinator.sync(DOCUMENT_ID)
        advanceUntilIdle()

        coVerify {
            api.saveUserInput(
                inputType = "question",
                documentId = DOCUMENT_ID,
                blockId = BLOCK_ID,
                userInput = NEW_REQUEST,
            )
        }
        assertTrue(dao.getOutbox(localId)?.uploaded == true)

        val acknowledged = UserInput.Question(
            blockId = BLOCK_ID,
            id = REMOTE_ID,
            timestamp = ACK_TIMESTAMP,
            answer = NEW_REQUEST.answer,
        )
        coEvery { api.userInput(DOCUMENT_ID) } returns Response.success(listOf(acknowledged))
        restartedCoordinator.sync(DOCUMENT_ID)
        advanceUntilIdle()

        assertNull(dao.getOutbox(localId))
        val stored = dao.getInput(localId)
        assertEquals(REMOTE_ID, stored?.id)
        assertEquals(ACK_TIMESTAMP, stored?.timestamp)
        assertFalse(stored?.id == localId)
    }

    @Test
    fun `serialized saves use monotonic revisions and the newest request reaches the server last`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = mockk<ResourcesApi>()
        val dao = FakeUserInputDao()
        val clock = FakeDeviceHelper(NEW_TIMESTAMP)
        val sync = userInputSync(api, dao, clock, dispatcher)
        val firstRequest = UserInputRequest.Question(BLOCK_ID, "first answer")
        val secondRequest = UserInputRequest.Question(BLOCK_ID, "second answer")
        val localId = firstRequest.localId(DOCUMENT_ID)
        val firstPostStarted = CompletableDeferred<Unit>()
        val releaseFirstPost = CompletableDeferred<Unit>()
        val posted = mutableListOf<UserInputRequest>()
        coEvery { api.saveUserInput(any(), any(), any(), any()) } coAnswers {
            posted += arg<UserInputRequest>(3)
            if (posted.size == 1) {
                firstPostStarted.complete(Unit)
                releaseFirstPost.await()
            }
        }

        sync.save(DOCUMENT_ID, firstRequest)
        runCurrent()
        firstPostStarted.await()
        sync.save(DOCUMENT_ID, secondRequest)
        runCurrent()

        val pending = dao.getOutbox(localId)
        assertEquals(NEW_TIMESTAMP + 1, pending?.revision)
        assertEquals(secondRequest, pending?.input)
        assertEquals(NEW_TIMESTAMP + 1, dao.getInput(localId)?.timestamp)

        releaseFirstPost.complete(Unit)
        advanceUntilIdle()

        assertEquals(firstRequest, posted.first())
        assertEquals(secondRequest, posted.last())
        assertTrue(posted.size >= 2)
        assertTrue(dao.getOutbox(localId)?.uploaded == true)
    }

    @Test
    fun `legacy id-null local input is conservatively recovered into the outbox`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = mockk<ResourcesApi>()
        val dao = FakeUserInputDao()
        val clock = FakeDeviceHelper(NEW_TIMESTAMP)
        val sync = userInputSync(api, dao, clock, dispatcher)
        val localId = NEW_REQUEST.localId(DOCUMENT_ID)
        dao.insertItem(
            UserInputEntity(
                localId = localId,
                id = null,
                documentId = DOCUMENT_ID,
                input = NEW_REQUEST.toInput(localId, OLD_TIMESTAMP),
                timestamp = OLD_TIMESTAMP,
            )
        )
        coEvery { api.userInput(DOCUMENT_ID) } returns Response.success(emptyList())
        coEvery { api.saveUserInput(any(), any(), any(), any()) } returns Unit

        sync.sync(DOCUMENT_ID)
        advanceUntilIdle()

        val recovered = dao.getOutbox(localId)
        assertEquals(NEW_REQUEST, recovered?.input)
        assertEquals(OLD_TIMESTAMP, recovered?.revision)
        coVerify {
            api.saveUserInput("question", DOCUMENT_ID, BLOCK_ID, NEW_REQUEST)
        }
    }

    @Test
    fun `server acknowledgement comparison preserves every supported request variant`() {
        val requests = listOf(
            UserInputRequest.Annotation(
                blockId = "pdf-1",
                pdfId = "pdf-1",
                data = listOf(PDFAuxAnnotations(2, listOf("Б & 漢字"))),
            ),
            UserInputRequest.Appeal("appeal-1", true),
            UserInputRequest.Checklist("checklist-1", listOf(0, 2)),
            UserInputRequest.Comment("comment-1", "Ține minte"),
            UserInputRequest.Completion("completion-1", mapOf("step" to "done")),
            UserInputRequest.Highlights(
                "highlight-1",
                listOf(Highlight(1, 4, 3, HighlightColor.YELLOW)),
            ),
            UserInputRequest.MultipleChoice("choice-1", 2),
            UserInputRequest.Poll("poll-1", 1),
            UserInputRequest.Question("question-1", "Lukas Б?"),
            UserInputRequest.Underlines(
                "underline-1",
                listOf(Underline(5, 9, 4, HighlightColor.BLUE)),
            ),
        )

        requests.forEach { request ->
            assertEquals(request, request.toInput(REMOTE_ID, ACK_TIMESTAMP).toRequestOrNull())
        }
    }

    private fun userInputSync(
        api: ResourcesApi,
        dao: FakeUserInputDao,
        clock: DeviceHelper,
        dispatcher: TestDispatcher,
    ): UserInputSync = UserInputSync(
        resourcesApi = api,
        userInputDao = dao,
        connectivityHelper = FakeConnectivityHelper(true),
        dispatcherProvider = TestDispatcherProvider(dispatcher),
        deviceHelper = clock,
    )

    private fun UserInput.Question.toRequest(): UserInputRequest.Question =
        UserInputRequest.Question(blockId, answer)

    private class FakeDeviceHelper(private val timestamp: Long) : DeviceHelper {
        override fun country(): String = "US"
        override fun nowEpochMilli(): Long = timestamp
    }

    private companion object {
        const val DOCUMENT_ID = "en-2026-03-01"
        const val BLOCK_ID = "question-1"
        const val REMOTE_ID = "remote-input-id"
        const val OLD_TIMESTAMP = 100L
        const val NEW_TIMESTAMP = 200L
        const val ACK_TIMESTAMP = 300L
        val NEW_REQUEST = UserInputRequest.Question(BLOCK_ID, "new local answer")
    }
}
