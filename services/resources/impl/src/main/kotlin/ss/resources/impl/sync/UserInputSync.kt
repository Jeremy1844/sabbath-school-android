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

import app.ss.network.NetworkResource
import app.ss.network.safeApiCall
import io.adventech.blockkit.model.input.UserInputRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ss.foundation.android.connectivity.ConnectivityHelper
import ss.foundation.coroutines.DispatcherProvider
import ss.foundation.coroutines.Scopable
import ss.foundation.coroutines.defaultScopable
import ss.lessons.api.ResourcesApi
import ss.libraries.storage.api.dao.UserInputDao
import ss.libraries.storage.api.entity.UserInputEntity
import ss.libraries.storage.api.entity.UserInputOutboxEntity
import ss.misc.DeviceHelper
import ss.resources.impl.ext.localId
import ss.resources.impl.ext.toInput
import ss.resources.impl.ext.toRequestOrNull
import ss.resources.impl.ext.type
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class UserInputSync @Inject constructor(
    private val resourcesApi: ResourcesApi,
    private val userInputDao: UserInputDao,
    private val connectivityHelper: ConnectivityHelper,
    private val dispatcherProvider: DispatcherProvider,
    private val deviceHelper: DeviceHelper,
) : Scopable by defaultScopable(dispatcherProvider) {

    private val exceptionLogger = CoroutineExceptionHandler { _, exception -> Timber.e(exception) }
    private val storageMutex = Mutex()
    private val uploadMutexes = ConcurrentHashMap<String, Mutex>()
    private val saveQueue = Channel<SaveCommand>(capacity = Channel.UNLIMITED)

    init {
        scope.launch(exceptionLogger) {
            for (command in saveQueue) {
                try {
                    persistAndScheduleUpload(command)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Throwable) {
                    Timber.e(exception, "Failed to persist user input")
                }
            }
        }
    }

    fun sync(documentId: String) {
        scope.launch(exceptionLogger) {
            val stateAtRequestStart = withContext(dispatcherProvider.io) {
                storageMutex.withLock {
                    recoverLegacyPendingInput(documentId)
                    userInputDao.getDocumentInputOnce(documentId).associateBy { it.localId }
                }
            }

            when (val response = safeApiCall(connectivityHelper) { resourcesApi.userInput(documentId) }) {
                is NetworkResource.Failure -> Unit
                is NetworkResource.Success -> response.value.body()?.let { data ->
                    withContext(dispatcherProvider.io) {
                        storageMutex.withLock {
                            mergeRemoteInput(documentId, stateAtRequestStart, data)
                        }
                    }
                }
            }

            uploadDocumentOutbox(documentId)
        }
    }

    fun save(documentId: String, userInput: UserInputRequest) {
        require(userInput != UserInputRequest.Unknown) { "Unknown user input cannot be saved" }
        check(saveQueue.trySend(SaveCommand(documentId, userInput)).isSuccess) {
            "User input save queue is unavailable"
        }
    }

    private suspend fun persistAndScheduleUpload(command: SaveCommand) {
        val localId = command.input.localId(command.documentId)
        withContext(dispatcherProvider.io) {
            storageMutex.withLock {
                val current = userInputDao.getInput(localId)
                val pending = userInputDao.getOutbox(localId)
                val revision = nextRevision(
                    now = deviceHelper.nowEpochMilli(),
                    current = current?.timestamp,
                    pending = pending?.revision,
                )
                val id = current?.id
                userInputDao.saveLocalInput(
                    item = UserInputEntity(
                        localId = localId,
                        id = id,
                        documentId = command.documentId,
                        input = command.input.toInput(id ?: localId, revision),
                        timestamp = revision,
                    ),
                    outbox = UserInputOutboxEntity(
                        localId = localId,
                        documentId = command.documentId,
                        input = command.input,
                        revision = revision,
                    ),
                )
            }
        }
        scope.launch(exceptionLogger) { uploadOutbox(localId) }
    }

    private suspend fun mergeRemoteInput(
        documentId: String,
        stateAtRequestStart: Map<String, UserInputEntity>,
        remoteInput: List<io.adventech.blockkit.model.input.UserInput>,
    ) {
        val newestRemoteByLocalId = remoteInput
            .filter { it.toRequestOrNull() != null }
            .groupBy { it.localId(documentId) }
            .mapValues { (_, versions) -> versions.maxBy { it.timestamp } }

        newestRemoteByLocalId.forEach { (localId, remote) ->
            val current = userInputDao.getInput(localId)
            if (current != stateAtRequestStart[localId]) return@forEach

            val remoteEntity = UserInputEntity(
                localId = localId,
                id = remote.id,
                documentId = documentId,
                input = remote,
                timestamp = remote.timestamp,
            )
            val pending = userInputDao.getOutbox(localId)
            if (pending != null) {
                if (remote.toRequestOrNull() == pending.input) {
                    userInputDao.acceptRemoteInput(remoteEntity, pending.revision)
                }
                return@forEach
            }

            if (current == null || remoteIsNewerOrEquivalent(current, remoteEntity)) {
                userInputDao.insertItem(remoteEntity)
            }
        }
    }

    private suspend fun recoverLegacyPendingInput(documentId: String) {
        userInputDao.getDocumentInputOnce(documentId)
            .filter { it.id == null && userInputDao.getOutbox(it.localId) == null }
            .forEach { entity ->
                entity.input.toRequestOrNull()?.let { input ->
                    userInputDao.insertOutbox(
                        UserInputOutboxEntity(
                            localId = entity.localId,
                            documentId = documentId,
                            input = input,
                            revision = entity.timestamp,
                        )
                    )
                }
            }
    }

    private suspend fun uploadDocumentOutbox(documentId: String) {
        val localIds = withContext(dispatcherProvider.io) {
            userInputDao.getDocumentOutbox(documentId).map { it.localId }
        }
        localIds.forEach { uploadOutbox(it) }
    }

    private suspend fun uploadOutbox(localId: String) {
        uploadMutexes.getOrPut(localId) { Mutex() }.withLock {
            while (true) {
                val pending = withContext(dispatcherProvider.io) {
                    userInputDao.getOutbox(localId)
                } ?: return
                if (pending.uploaded) return
                val result = safeApiCall(connectivityHelper) {
                    resourcesApi.saveUserInput(
                        inputType = pending.input.type(),
                        documentId = pending.documentId,
                        blockId = pending.input.blockId,
                        userInput = pending.input,
                    )
                }
                if (result is NetworkResource.Failure) return

                val latest = withContext(dispatcherProvider.io) {
                    userInputDao.markOutboxUploaded(pending)
                    userInputDao.getOutbox(localId)
                }
                if (latest == null || latest.uploaded) return
            }
        }
    }

    private fun remoteIsNewerOrEquivalent(current: UserInputEntity, remote: UserInputEntity): Boolean {
        if (remote.timestamp > current.timestamp) return true
        return remote.timestamp == current.timestamp &&
            remote.input.toRequestOrNull() == current.input.toRequestOrNull()
    }

    private fun nextRevision(now: Long, current: Long?, pending: Long?): Long =
        maxOf(now, current.nextValue(), pending.nextValue())

    private fun Long?.nextValue(): Long = when (this) {
        null -> Long.MIN_VALUE
        Long.MAX_VALUE -> Long.MAX_VALUE
        else -> this + 1
    }

    private data class SaveCommand(
        val documentId: String,
        val input: UserInputRequest,
    )
}
