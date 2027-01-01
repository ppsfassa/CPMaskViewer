package com.example.cpmaskviewer

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BatchProgress(
    val current: Int,
    val total: Int,
    val fileName: String
)

data class OverwritePrompt(
    val entry: ImageEntry,
    val existingUri: Uri,
    val targetFileName: String
)

sealed interface ViewerEvent {
    data class Toast(val message: String) : ViewerEvent
    data class ShareImage(val uri: Uri, val fileName: String) : ViewerEvent
}

data class ViewerUiState(
    val imageEntries: List<ImageEntry> = emptyList(),
    val inputFolderUri: Uri? = null,
    val inputFolderName: String? = null,
    val outputFolderUri: Uri? = null,
    val outputFolderName: String? = null,
    val passwordInput: String = CPMaskProcessor.DEFAULT_PASSWORD,
    val appliedPassword: String = CPMaskProcessor.DEFAULT_PASSWORD,
    val passwordHistory: List<String> = emptyList(),
    val hasUnsupportedPasswordChars: Boolean = false,
    val showOriginal: Boolean = false,
    val currentPage: Int = 0,
    val pendingScrollPage: Int? = null,
    val cacheVersion: Int = 0,
    val isLoadingFolder: Boolean = false,
    val isLoadingCurrent: Boolean = false,
    val isSaving: Boolean = false,
    val singleImageMode: Boolean = false,
    val batchOverwriteExisting: Boolean = false,
    val batchProgress: BatchProgress? = null,
    val overwritePrompt: OverwritePrompt? = null,
    val errorMessage: String? = null
)

class ViewerViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = ImageRepository(application)
    private val processor = CPMaskProcessor()

    private val maxCacheBytes = run {
        val heapBytes = Runtime.getRuntime().maxMemory().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        (heapBytes / 8).coerceIn(16 * 1024 * 1024, 96 * 1024 * 1024)
    }

    // Do NOT call bitmap.recycle() on eviction because PhotoView may still be drawing an evicted frame.
    private val bitmapCache = object : LruCache<String, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private val _uiState = MutableStateFlow(
        run {
            val savedPass = repository.getSavedPassword()
            ViewerUiState(
                passwordInput = savedPass,
                appliedPassword = savedPass,
                passwordHistory = repository.getPasswordHistory(),
                hasUnsupportedPasswordChars = CPMaskProcessor.hasUnsupportedPasswordChars(savedPass)
            )
        }
    )
    val uiState: StateFlow<ViewerUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<ViewerEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<ViewerEvent> = _events.asSharedFlow()

    private var passwordDebounceJob: Job? = null
    private var loadPageJob: Job? = null
    private var prefetchJob: Job? = null
    private var batchSaveJob: Job? = null
    private var folderLoadJob: Job? = null

    init {
        restorePersistedFolders()
    }

    private fun restorePersistedFolders() {
        val outputUri = repository.getPersistedOutputFolderUri()
        if (outputUri != null) {
            _uiState.update {
                it.copy(
                    outputFolderUri = outputUri,
                    outputFolderName = repository.getDisplayName(outputUri)
                )
            }
        }

        val inputUri = repository.getPersistedInputFolderUri()
        if (inputUri != null) {
            loadInputFolder(inputUri, persist = false)
        }
    }

    fun selectInputFolder(uri: Uri) {
        repository.takeFolderPermission(uri, writeAccess = false)
        loadInputFolder(uri, persist = true)
    }

    private fun loadInputFolder(uri: Uri, persist: Boolean) {
        folderLoadJob?.cancel()
        loadPageJob?.cancel()
        prefetchJob?.cancel()

        if (persist) {
            repository.saveInputFolderUri(uri)
        }

        folderLoadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    inputFolderUri = uri,
                    inputFolderName = repository.getDisplayName(uri),
                    isLoadingFolder = true,
                    singleImageMode = false,
                    errorMessage = null
                )
            }
            val entries = repository.listImagesInFolder(uri)
            val savedPage = repository.getLastPageForFolder(uri)
                .coerceIn(0, (entries.size - 1).coerceAtLeast(0))

            bitmapCache.evictAll()
            _uiState.update {
                it.copy(
                    imageEntries = entries,
                    currentPage = savedPage,
                    pendingScrollPage = if (entries.isNotEmpty()) savedPage else null,
                    isLoadingFolder = false,
                    cacheVersion = it.cacheVersion + 1
                )
            }
            if (entries.isEmpty()) {
                _uiState.update { it.copy(isLoadingCurrent = false) }
            } else {
                loadAndPrefetch(savedPage)
            }
        }
    }

    fun selectOutputFolder(uri: Uri) {
        repository.takeFolderPermission(uri, writeAccess = true)
        repository.saveOutputFolderUri(uri)
        _uiState.update {
            it.copy(
                outputFolderUri = uri,
                outputFolderName = repository.getDisplayName(uri)
            )
        }
        emitToast("保存先を設定しました")
    }

    fun openSingleImage(uri: Uri) {
        folderLoadJob?.cancel()
        loadPageJob?.cancel()
        prefetchJob?.cancel()

        val name = repository.getDisplayName(uri)
        bitmapCache.evictAll()
        _uiState.update {
            it.copy(
                imageEntries = listOf(ImageEntry(uri = uri, name = name)),
                currentPage = 0,
                pendingScrollPage = 0,
                singleImageMode = true,
                isLoadingFolder = false,
                errorMessage = null,
                cacheVersion = it.cacheVersion + 1
            )
        }
        loadAndPrefetch(0)
    }

    fun handleExternalIntent(intent: Intent?) {
        if (intent == null) return
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> extractStreamUri(intent)
            else -> null
        } ?: return
        openSingleImage(uri)
    }

    private fun extractStreamUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }

    fun onPendingScrollConsumed() {
        _uiState.update { it.copy(pendingScrollPage = null) }
    }

    fun onPageChanged(page: Int) {
        val state = _uiState.value
        if (page !in state.imageEntries.indices) return
        if (page == state.currentPage && getCachedBitmap(page) != null) return

        _uiState.update { it.copy(currentPage = page, errorMessage = null) }
        if (!state.singleImageMode) {
            state.inputFolderUri?.let { repository.saveLastPageForFolder(it, page) }
        }
        loadAndPrefetch(page)
    }

    fun onPasswordInputChanged(value: String) {
        val hasUnsupported = CPMaskProcessor.hasUnsupportedPasswordChars(value)
        _uiState.update {
            it.copy(
                passwordInput = value,
                hasUnsupportedPasswordChars = hasUnsupported
            )
        }
        passwordDebounceJob?.cancel()
        passwordDebounceJob = viewModelScope.launch {
            delay(PASSWORD_DEBOUNCE_MS)
            applyPasswordInternal(value, recordHistory = false)
        }
    }

    fun applyPasswordNow(password: String = _uiState.value.passwordInput, recordHistory: Boolean = true) {
        passwordDebounceJob?.cancel()
        applyPasswordInternal(password, recordHistory = recordHistory)
    }

    fun selectPasswordFromHistory(password: String) {
        _uiState.update {
            it.copy(
                passwordInput = password,
                hasUnsupportedPasswordChars = CPMaskProcessor.hasUnsupportedPasswordChars(password)
            )
        }
        applyPasswordNow(password, recordHistory = true)
    }

    fun removePasswordFromHistory(password: String) {
        val updated = repository.removePasswordFromHistory(password)
        _uiState.update { it.copy(passwordHistory = updated) }
    }

    private fun applyPasswordInternal(password: String, recordHistory: Boolean) {
        val prev = _uiState.value
        repository.savePassword(password)
        val history = if (recordHistory) {
            repository.addPasswordToHistory(password)
        } else {
            prev.passwordHistory
        }

        if (password == prev.appliedPassword) {
            if (history != prev.passwordHistory) {
                _uiState.update { it.copy(passwordHistory = history) }
            }
            return
        }

        _uiState.update {
            it.copy(
                appliedPassword = password,
                passwordHistory = history,
                errorMessage = null
            )
        }

        if (!prev.showOriginal && prev.imageEntries.isNotEmpty()) {
            loadAndPrefetch(prev.currentPage)
        }
    }

    fun toggleShowOriginal() {
        val nextShowOriginal = !_uiState.value.showOriginal
        _uiState.update { it.copy(showOriginal = nextShowOriginal, errorMessage = null) }
        if (_uiState.value.imageEntries.isNotEmpty()) {
            loadAndPrefetch(_uiState.value.currentPage)
        }
    }

    fun setBatchOverwriteExisting(overwrite: Boolean) {
        _uiState.update { it.copy(batchOverwriteExisting = overwrite) }
    }

    fun cacheKeyFor(entry: ImageEntry, password: String, showOriginal: Boolean): String {
        val mode = if (showOriginal) ORIGINAL_CACHE_TAG else CPMaskProcessor.normalizePassword(password)
        return "${entry.uri}|$mode"
    }

    fun getCachedBitmap(page: Int): Bitmap? {
        val state = _uiState.value
        val entry = state.imageEntries.getOrNull(page) ?: return null
        return bitmapCache.get(cacheKeyFor(entry, state.appliedPassword, state.showOriginal))
    }

    private fun loadAndPrefetch(page: Int) {
        val state = _uiState.value
        val entry = state.imageEntries.getOrNull(page) ?: return
        val password = state.appliedPassword
        val showOriginal = state.showOriginal
        val currentKey = cacheKeyFor(entry, password, showOriginal)

        val cached = bitmapCache.get(currentKey)
        if (cached != null) {
            loadPageJob?.cancel()
            _uiState.update { it.copy(isLoadingCurrent = false, errorMessage = null) }
            startPrefetch(page, state.imageEntries, password, showOriginal)
            return
        }

        loadPageJob?.cancel()
        prefetchJob?.cancel()
        loadPageJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingCurrent = true, errorMessage = null) }
            try {
                val bmp = decodeAndMaybeProcess(entry.uri, password, showOriginal)
                if (bmp == null) {
                    _uiState.update {
                        it.copy(
                            isLoadingCurrent = false,
                            errorMessage = "画像の読み込みに失敗しました"
                        )
                    }
                    return@launch
                }
                bitmapCache.put(currentKey, bmp)
                _uiState.update {
                    it.copy(
                        isLoadingCurrent = false,
                        cacheVersion = it.cacheVersion + 1
                    )
                }
                startPrefetch(page, _uiState.value.imageEntries, password, showOriginal)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingCurrent = false,
                        errorMessage = "画像処理中にエラーが発生しました"
                    )
                }
            }
        }
    }

    private fun startPrefetch(
        currentPage: Int,
        entries: List<ImageEntry>,
        password: String,
        showOriginal: Boolean
    ) {
        prefetchJob?.cancel()
        val neighbors = listOf(currentPage + 1, currentPage - 1)
            .filter { it in entries.indices }
        if (neighbors.isEmpty()) return

        prefetchJob = viewModelScope.launch {
            for (idx in neighbors) {
                val entry = entries[idx]
                val key = cacheKeyFor(entry, password, showOriginal)
                if (bitmapCache.get(key) != null) continue
                try {
                    val bmp = decodeAndMaybeProcess(entry.uri, password, showOriginal)
                    if (bmp != null) {
                        bitmapCache.put(key, bmp)
                        _uiState.update { it.copy(cacheVersion = it.cacheVersion + 1) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort prefetch; ignore failures until user visits page.
                }
            }
        }
    }

    private suspend fun decodeAndMaybeProcess(
        uri: Uri,
        password: String,
        showOriginal: Boolean
    ): Bitmap? {
        val raw = repository.loadMutableBitmap(uri) ?: return null
        return if (showOriginal) {
            raw
        } else {
            processor.processImage(raw, password)
        }
    }

    // --- Single save ---

    fun saveCurrentImage() {
        val state = _uiState.value
        if (state.isSaving) return

        val folderUri = state.outputFolderUri
        if (folderUri == null) {
            emitToast("設定から保存先フォルダを選択してください")
            return
        }
        val entry = state.imageEntries.getOrNull(state.currentPage) ?: return
        val password = state.appliedPassword

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }
            try {
                val bmp = getOrProcessDecryptedBitmap(entry, password)
                if (bmp == null) {
                    emitToast("保存する画像の処理に失敗しました")
                    return@launch
                }
                when (
                    val result = repository.saveBitmapToFolder(
                        bitmap = bmp,
                        folderUri = folderUri,
                        originalFileName = entry.name
                    )
                ) {
                    is SaveResult.Saved -> {
                        val suffix = if (result.overwritten) "上書き保存" else "保存"
                        emitToast("${suffix}しました: ${result.fileName}")
                    }
                    is SaveResult.AlreadyExists -> {
                        _uiState.update {
                            it.copy(
                                overwritePrompt = OverwritePrompt(
                                    entry = entry,
                                    existingUri = result.existingUri,
                                    targetFileName = result.fileName
                                )
                            )
                        }
                    }
                    is SaveResult.Error -> emitToast("保存に失敗しました: ${result.message}")
                }
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun resolveOverwritePrompt(overwrite: Boolean, renameDuplicate: Boolean) {
        val prompt = _uiState.value.overwritePrompt ?: return
        val folderUri = _uiState.value.outputFolderUri
        _uiState.update { it.copy(overwritePrompt = null) }

        if ((!overwrite && !renameDuplicate) || folderUri == null) return

        val password = _uiState.value.appliedPassword
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }
            try {
                val bmp = getOrProcessDecryptedBitmap(prompt.entry, password)
                if (bmp == null) {
                    emitToast("保存する画像の処理に失敗しました")
                    return@launch
                }
                when (
                    val result = repository.saveBitmapToFolder(
                        bitmap = bmp,
                        folderUri = folderUri,
                        originalFileName = prompt.entry.name,
                        overwriteExisting = overwrite,
                        knownExistingUri = prompt.existingUri,
                        allowDuplicateRename = renameDuplicate
                    )
                ) {
                    is SaveResult.Saved -> {
                        val suffix = if (result.overwritten) "上書き保存" else "保存"
                        emitToast("${suffix}しました: ${result.fileName}")
                    }
                    is SaveResult.AlreadyExists -> {
                        emitToast("同名ファイルが既に存在します")
                    }
                    is SaveResult.Error -> emitToast("保存に失敗しました: ${result.message}")
                }
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    // --- Batch save ---

    fun startBatchSave() {
        val state = _uiState.value
        if (batchSaveJob?.isActive == true) return
        val folderUri = state.outputFolderUri
        if (folderUri == null) {
            emitToast("先に保存先フォルダを選択してください")
            return
        }
        val entries = state.imageEntries
        if (entries.isEmpty()) {
            emitToast("保存対象の画像がありません")
            return
        }
        val password = state.appliedPassword
        val overwrite = state.batchOverwriteExisting

        batchSaveJob = viewModelScope.launch {
            var savedCount = 0
            var skippedCount = 0
            var errorCount = 0
            try {
                entries.forEachIndexed { index, entry ->
                    _uiState.update {
                        it.copy(
                            batchProgress = BatchProgress(
                                current = index + 1,
                                total = entries.size,
                                fileName = entry.name
                            )
                        )
                    }
                    val bmp = getOrProcessDecryptedBitmap(entry, password, cacheResult = false)
                    if (bmp == null) {
                        errorCount++
                        return@forEachIndexed
                    }
                    when (
                        repository.saveBitmapToFolder(
                            bitmap = bmp,
                            folderUri = folderUri,
                            originalFileName = entry.name,
                            overwriteExisting = overwrite
                        )
                    ) {
                        is SaveResult.Saved -> savedCount++
                        is SaveResult.AlreadyExists -> skippedCount++
                        is SaveResult.Error -> errorCount++
                    }
                }
                val summary = buildString {
                    append("一括保存完了: ${savedCount}件")
                    if (skippedCount > 0) append(" / スキップ: ${skippedCount}件")
                    if (errorCount > 0) append(" / 失敗: ${errorCount}件")
                }
                emitToast(summary)
            } catch (_: CancellationException) {
                emitToast("一括保存をキャンセルしました（${savedCount}件保存済み）")
            } finally {
                _uiState.update { it.copy(batchProgress = null) }
            }
        }
    }

    fun cancelBatchSave() {
        batchSaveJob?.cancel()
    }

    // --- Share ---

    fun shareCurrentImage() {
        val state = _uiState.value
        val entry = state.imageEntries.getOrNull(state.currentPage) ?: return
        val password = state.appliedPassword
        val showOriginal = state.showOriginal

        viewModelScope.launch {
            val bmp = if (showOriginal) {
                bitmapCache.get(cacheKeyFor(entry, password, true))
                    ?: repository.loadMutableBitmap(entry.uri)
            } else {
                getOrProcessDecryptedBitmap(entry, password)
            }
            if (bmp == null) {
                emitToast("共有する画像の準備に失敗しました")
                return@launch
            }
            val shareUri = repository.prepareShareUri(bmp, entry.name)
            if (shareUri == null) {
                emitToast("共有ファイルの作成に失敗しました")
                return@launch
            }
            _events.emit(ViewerEvent.ShareImage(shareUri, entry.name))
        }
    }

    private suspend fun getOrProcessDecryptedBitmap(
        entry: ImageEntry,
        password: String,
        cacheResult: Boolean = true
    ): Bitmap? {
        val key = cacheKeyFor(entry, password, showOriginal = false)
        bitmapCache.get(key)?.let { return it }
        return decodeAndMaybeProcess(entry.uri, password, showOriginal = false)?.also { bmp ->
            if (cacheResult) bitmapCache.put(key, bmp)
        }
    }

    private fun emitToast(message: String) {
        _events.tryEmit(ViewerEvent.Toast(message))
    }

    override fun onCleared() {
        super.onCleared()
        bitmapCache.evictAll()
        processor.clearMapCache()
    }

    companion object {
        private const val PASSWORD_DEBOUNCE_MS = 400L
        private const val ORIGINAL_CACHE_TAG = "__ORIGINAL__"
    }
}
