package com.revbackup.core.installer

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class InstallSessionEvent(
    val packageName: String,
    val status: Int,
    val message: String,
    val isPendingUserAction: Boolean = false,
    val sessionId: Int = -1
)

object InstallResultBus {
    private val _events = MutableSharedFlow<InstallSessionEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<InstallSessionEvent> = _events.asSharedFlow()

    fun post(event: InstallSessionEvent) {
        _events.tryEmit(event)
    }
}
