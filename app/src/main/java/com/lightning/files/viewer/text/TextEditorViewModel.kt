/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.viewer.text

import android.content.Context
import android.os.Parcelable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lightning.files.filejob.FileJobService
import com.lightning.files.provider.common.newInputStream
import com.lightning.files.provider.common.readAllBytes
import com.lightning.files.provider.common.size
import com.lightning.files.util.ActionState
import com.lightning.files.util.DataState
import com.lightning.files.util.isFinished
import com.lightning.files.util.isReady
import com.lightning.files.util.toError
import com.lightning.files.util.toLoading
import java8.nio.file.Files
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

enum class LineEnding(val label: String) {
    LF("LF"),
    CRLF("CRLF")
}

class FileTooLargeException(val fileSize: Long) :
    IOException("File size $fileSize exceeds 10 MB editor limit")

data class LoadedTextInfo(
    val text: String,
    val fileSize: Long,
    val lineEnding: LineEnding,
    val isLargeFileWarning: Boolean,
    val isPreviewOnly: Boolean,
    val isReadOnly: Boolean,
    val disableSyntaxHighlighting: Boolean
)

private data class LoadedBytesPayload(
    val bytes: ByteArray,
    val fileSize: Long,
    val isLargeFileWarning: Boolean,
    val isPreviewOnly: Boolean,
    val isReadOnly: Boolean,
    val disableSyntaxHighlighting: Boolean
)

class TextEditorViewModel(file: Path) : ViewModel() {
    private val _file = MutableStateFlow(file)
    val file = _file.asStateFlow()

    private val _bytesState = MutableStateFlow<DataState<LoadedBytesPayload>>(DataState.Loading())

    private var loadJob: Job? = null
    private var reloadJob: Job? = null

    init {
        viewModelScope.launch {
            _file.collectLatest {
                loadJob?.cancel()?.also { loadJob = null }
                reloadJob?.cancel()?.also { reloadJob = null }
                loadJob = launch {
                    mapFileToBytesState(it, previewFirstMb = false)
                    if (isActive) {
                        loadJob = null
                    }
                }
            }
        }
    }

    fun reload() {
        viewModelScope.launch {
            loadJob?.cancel()?.also { loadJob = null }
            reloadJob?.cancel()?.also { reloadJob = null }
            reloadJob = launch {
                mapFileToBytesState(_file.value, previewFirstMb = false)
                if (isActive) {
                    reloadJob = null
                }
            }
        }
    }

    fun loadPreviewFirstMb() {
        viewModelScope.launch {
            loadJob?.cancel()?.also { loadJob = null }
            reloadJob?.cancel()?.also { reloadJob = null }
            reloadJob = launch {
                mapFileToBytesState(_file.value, previewFirstMb = true)
                if (isActive) {
                    reloadJob = null
                }
            }
        }
    }

    private suspend fun mapFileToBytesState(file: Path, previewFirstMb: Boolean) {
        _bytesState.value = _bytesState.value.toLoading()
        try {
            val payload = runInterruptible(Dispatchers.IO) {
                val size = file.size()
                val isLogFile = file.fileName?.toString()?.endsWith(".log", ignoreCase = true) == true
                val isFsReadOnly = file.fileSystem.isReadOnly
                val isNotWritable = runCatching {
                    // Only check Files.isWritable when supported; remote providers default to writable.
                    file.fileSystem.provider().scheme == "file" && !Files.isWritable(file)
                }.getOrDefault(false)
                val baseReadOnly = isFsReadOnly || isLogFile || isNotWritable

                if (size > HARD_MAX_FILE_SIZE && !previewFirstMb) {
                    throw FileTooLargeException(size)
                }

                if (previewFirstMb) {
                    val bytes = readFirstBytes(file, PREVIEW_FILE_SIZE)
                    LoadedBytesPayload(
                        bytes = bytes,
                        fileSize = size,
                        isLargeFileWarning = true,
                        isPreviewOnly = true,
                        isReadOnly = true,
                        disableSyntaxHighlighting = true
                    )
                } else {
                    val bytes = file.readAllBytes()
                    val isLargeWarning = size >= SOFT_LARGE_FILE_SIZE
                    LoadedBytesPayload(
                        bytes = bytes,
                        fileSize = size,
                        isLargeFileWarning = isLargeWarning,
                        isPreviewOnly = false,
                        isReadOnly = baseReadOnly || isLargeWarning,
                        disableSyntaxHighlighting = isLargeWarning
                    )
                }
            }
            currentCoroutineContext().ensureActive()
            _bytesState.value = DataState.Success(payload)
        } catch (e: CancellationException) {
            e.printStackTrace()
        } catch (e: Exception) {
            _bytesState.value = _bytesState.value.toError(e)
        }
    }

    private fun readFirstBytes(file: Path, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(maxBytes.coerceAtMost(64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var remaining = maxBytes
        file.newInputStream().use { input ->
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read <= 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
        return out.toByteArray()
    }

    val encoding = MutableStateFlow(StandardCharsets.UTF_8)

    private val _textState = MutableStateFlow<DataState<LoadedTextInfo>>(DataState.Loading())
    val textState = _textState.asStateFlow()

    private val _lineEnding = MutableStateFlow(LineEnding.LF)
    val lineEnding = _lineEnding.asStateFlow()

    init {
        viewModelScope.launch {
            _bytesState.combine(encoding) { bytesState, encoding -> bytesState to encoding }
                .collectLatest { (bytesState, encoding) ->
                    when (bytesState) {
                        is DataState.Loading -> _textState.value = _textState.value.toLoading()
                        is DataState.Success -> {
                            _textState.value = _textState.value.toLoading()
                            try {
                                val payload = bytesState.data
                                val (text, detectedLineEnding) = withContext(Dispatchers.Default) {
                                    val raw = String(payload.bytes, encoding)
                                    val ending = if (raw.contains("\r\n")) {
                                        LineEnding.CRLF
                                    } else {
                                        LineEnding.LF
                                    }
                                    raw to ending
                                }
                                currentCoroutineContext().ensureActive()
                                _lineEnding.value = detectedLineEnding
                                _textState.value = DataState.Success(
                                    LoadedTextInfo(
                                        text = text,
                                        fileSize = payload.fileSize,
                                        lineEnding = detectedLineEnding,
                                        isLargeFileWarning = payload.isLargeFileWarning,
                                        isPreviewOnly = payload.isPreviewOnly,
                                        isReadOnly = payload.isReadOnly,
                                        disableSyntaxHighlighting = payload.disableSyntaxHighlighting
                                    )
                                )
                            } catch (e: CancellationException) {
                                e.printStackTrace()
                            } catch (e: Exception) {
                                _textState.value = _textState.value.toError(e)
                            }
                        }
                        is DataState.Error ->
                            _textState.value = _textState.value.toError(bytesState.throwable)
                    }
                }
        }
    }

    val isTextChanged = MutableStateFlow(false)

    private val _writeFileState =
        MutableStateFlow<ActionState<Pair<Path, String>, Unit>>(ActionState.Ready())
    val writeFileState = _writeFileState.asStateFlow()

    fun writeFile(path: Path, text: String, context: Context) {
        viewModelScope.launch {
            check(_writeFileState.value.isReady)
            val argument = path to text
            _writeFileState.value = ActionState.Running(argument)
            val targetEnding = _lineEnding.value
            val bytes = withContext(Dispatchers.Default) {
                val normalized = text.replace("\r\n", "\n")
                val finalContent = if (targetEnding == LineEnding.CRLF) {
                    normalized.replace("\n", "\r\n")
                } else {
                    normalized
                }
                finalContent.toByteArray(encoding.value)
            }
            FileJobService.write(path, bytes, context) { successful ->
                if (successful) {
                    loadJob?.cancel()?.also { loadJob = null }
                    reloadJob?.cancel()?.also { reloadJob = null }
                    val existing = (_bytesState.value as? DataState.Success)?.data
                    _bytesState.value = DataState.Success(
                        LoadedBytesPayload(
                            bytes = bytes,
                            fileSize = bytes.size.toLong(),
                            isLargeFileWarning = existing?.isLargeFileWarning == true,
                            isPreviewOnly = existing?.isPreviewOnly == true,
                            isReadOnly = existing?.isReadOnly == true,
                            disableSyntaxHighlighting = existing?.disableSyntaxHighlighting == true
                        )
                    )
                }
                _writeFileState.value = if (successful) {
                    ActionState.Success(argument, Unit)
                } else {
                    ActionState.Error(argument, Throwable())
                }
            }
        }
    }

    fun finishWritingFile() {
        viewModelScope.launch {
            check(_writeFileState.value.isFinished)
            _writeFileState.value = ActionState.Ready()
        }
    }

    private var editorSavedState: Parcelable? = null

    fun setEditTextSavedState(editTextSavedState: Parcelable?) {
        this.editorSavedState = editTextSavedState
    }

    fun removeEditTextSavedState(): Parcelable? {
        val savedState = editorSavedState
        editorSavedState = null
        return savedState
    }

    companion object {
        const val SOFT_LARGE_FILE_SIZE = 2L * 1024L * 1024L
        const val HARD_MAX_FILE_SIZE = 10L * 1024L * 1024L
        const val PREVIEW_FILE_SIZE = 1024 * 1024
    }
}
