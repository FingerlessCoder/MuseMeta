package com.mymusicplayer.ui.screens.group

import androidx.lifecycle.ViewModel
import com.mymusicplayer.data.group.GroupPlaybackManager
import com.mymusicplayer.data.group.GroupPlaybackState
import kotlinx.coroutines.flow.StateFlow

class GroupPlaybackViewModel(
    private val manager: GroupPlaybackManager
) : ViewModel() {

    val state: StateFlow<GroupPlaybackState> = manager.state

    fun startHosting() = manager.startHosting()
    fun startJoining() = manager.startJoining()
    fun connectToHost(endpointId: String) = manager.connectToHost(endpointId)
    fun acceptConnection(endpointId: String) = manager.acceptConnection(endpointId)
    fun rejectConnection(endpointId: String) = manager.rejectConnection(endpointId)
    fun shareCurrentTrack() = manager.shareCurrentTrack()
    fun endSession() = manager.endSession()
    fun clearError() = manager.clearError()
    fun reportPermissionDenied() = manager.reportPermissionDenied()
    fun reportUnavailable(reason: String) = manager.reportUnavailable(reason)
}
