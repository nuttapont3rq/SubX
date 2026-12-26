package com.subx.subtitletool.ui.main

import android.net.Uri
import androidx.lifecycle.ViewModel
import com.subx.subtitletool.core.model.JobState
import com.subx.subtitletool.service.SubtitleJobService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MainViewModel : ViewModel() {
    val jobState: StateFlow<JobState> = SubtitleJobService.state

    private val _selectedMediaUri = MutableStateFlow<Uri?>(null)
    val selectedMediaUri: StateFlow<Uri?> = _selectedMediaUri.asStateFlow()

    fun setMediaUri(uri: Uri?) {
        _selectedMediaUri.value = uri
    }
}
