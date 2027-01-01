package com.thripleq.cirro.ui.roaming

import androidx.lifecycle.ViewModel
import com.thripleq.cirro.core.model.RoamingMode
import com.thripleq.cirro.core.playback.RoamingController
import com.thripleq.cirro.core.playback.RoamingState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class RoamingViewModel @Inject constructor(
    private val controller: RoamingController,
) : ViewModel() {

    val state: StateFlow<RoamingState> = controller.state
    val messages: SharedFlow<String> = controller.messages

    fun start(mode: RoamingMode) = controller.start(mode)
    fun stop() = controller.stop()
}
