package com.example.cpmaskviewer

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.cpmaskviewer.ui.theme.CPMaskViewerTheme
import com.github.chrisbanes.photoview.PhotoView
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val viewModel: ViewerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) {
            viewModel.handleExternalIntent(intent)
        }

        setContent {
            CPMaskViewerTheme(darkTheme = true, dynamicColor = false) {
                ViewerScreen(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.handleExternalIntent(intent)
    }
}

private val ViewerBackground = Color(0xFF121212)
private val OverlayBarColor = Color(0xCC1B1B1F)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerScreen(viewModel: ViewerViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by viewModel.uiState.collectAsState()

    var showControls by rememberSaveable { mutableStateOf(true) }
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }

    val pagerState = rememberPagerState(
        initialPage = state.currentPage,
        pageCount = { state.imageEntries.size }
    )

    // One-shot Toast / Share events
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is ViewerEvent.Toast ->
                    Toast.makeText(context, event.message, Toast.LENGTH_SHORT).show()
                is ViewerEvent.ShareImage -> {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, event.uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "画像を共有"))
                }
            }
        }
    }

    // Apply requested programmatic scroll (folder open / restore / single image)
    LaunchedEffect(state.pendingScrollPage, state.imageEntries.size) {
        val target = state.pendingScrollPage ?: return@LaunchedEffect
        if (state.imageEntries.isNotEmpty()) {
            val safeTarget = target.coerceIn(0, state.imageEntries.lastIndex)
            if (pagerState.currentPage != safeTarget) {
                pagerState.scrollToPage(safeTarget)
            }
            viewModel.onPendingScrollConsumed()
        }
    }

    // Sync user swipe back to ViewModel (avoid racing with pendingScrollPage)
    LaunchedEffect(pagerState.currentPage, state.imageEntries.size, state.pendingScrollPage) {
        if (state.imageEntries.isNotEmpty() && state.pendingScrollPage == null) {
            viewModel.onPageChanged(pagerState.currentPage)
        }
    }

    val inputFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            viewModel.selectInputFolder(it)
            showSettingsSheet = false
        }
    }

    val singleImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            viewModel.openSingleImage(it)
            showSettingsSheet = false
        }
    }

    val outputFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let { viewModel.selectOutputFolder(it) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ViewerBackground)
    ) {
        when {
            state.isLoadingFolder -> {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator(color = Color.White)
                    Spacer(Modifier.height(12.dp))
                    Text("フォルダを読み込み中...", color = Color.White)
                }
            }

            state.imageEntries.isEmpty() -> {
                EmptyStateContent(
                    password = state.appliedPassword,
                    inputFolderName = state.inputFolderName,
                    onPickFolder = { inputFolderLauncher.launch(null) },
                    onPickSingleImage = { singleImageLauncher.launch(arrayOf("image/*")) },
                    onOpenSettings = { showSettingsSheet = true },
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(24.dp)
                )
            }

            else -> {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    beyondViewportPageCount = 1,
                    pageSpacing = 12.dp,
                    userScrollEnabled = true
                ) { page ->
                    val bitmap = remember(
                        page,
                        state.cacheVersion,
                        state.appliedPassword,
                        state.showOriginal,
                        state.imageEntries
                    ) {
                        viewModel.getCachedBitmap(page)
                    }

                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        if (bitmap != null) {
                            PhotoViewerPage(
                                bitmap = bitmap,
                                onTap = { showControls = !showControls }
                            )
                        } else if (page == pagerState.currentPage && state.errorMessage != null) {
                            Text(
                                text = state.errorMessage ?: "読み込みに失敗しました",
                                color = Color(0xFFFFB4AB),
                                modifier = Modifier
                                    .clickable { showControls = !showControls }
                                    .padding(16.dp)
                            )
                        } else {
                            CircularProgressIndicator(
                                color = Color.White.copy(alpha = 0.85f),
                                modifier = Modifier.size(36.dp)
                            )
                        }
                    }
                }
            }
        }

        // Top translucent overlay bar
        AnimatedVisibility(
            visible = showControls && state.imageEntries.isNotEmpty(),
            enter = fadeIn() + slideInVertically(initialOffsetY = { -it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { -it }),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            val currentEntry = state.imageEntries.getOrNull(pagerState.currentPage)
            TopOverlayBar(
                pageIndex = pagerState.currentPage,
                totalCount = state.imageEntries.size,
                fileName = currentEntry?.name.orEmpty(),
                showOriginal = state.showOriginal,
                onToggleCompare = { viewModel.toggleShowOriginal() },
                onShare = { viewModel.shareCurrentImage() },
                onOpenSettings = { showSettingsSheet = true }
            )
        }

        // Bottom translucent overlay bar
        AnimatedVisibility(
            visible = showControls && state.imageEntries.isNotEmpty(),
            enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            BottomOverlayBar(
                currentPage = pagerState.currentPage,
                totalCount = state.imageEntries.size,
                isSaving = state.isSaving,
                hasOutputFolder = state.outputFolderUri != null,
                onJumpToPage = { target ->
                    scope.launch { pagerState.scrollToPage(target) }
                },
                onPrev = {
                    val prev = (pagerState.currentPage - 1).coerceAtLeast(0)
                    scope.launch { pagerState.animateScrollToPage(prev) }
                },
                onNext = {
                    val next = (pagerState.currentPage + 1).coerceAtMost(state.imageEntries.lastIndex)
                    scope.launch { pagerState.animateScrollToPage(next) }
                },
                onSave = {
                    if (state.outputFolderUri == null) {
                        Toast.makeText(context, "保存先フォルダを選択してください", Toast.LENGTH_SHORT).show()
                        showSettingsSheet = true
                    } else {
                        viewModel.saveCurrentImage()
                    }
                }
            )
        }
    }

    if (showSettingsSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSettingsSheet = false },
            sheetState = sheetState
        ) {
            SettingsSheetContent(
                state = state,
                onPickInputFolder = { inputFolderLauncher.launch(null) },
                onPickSingleImage = { singleImageLauncher.launch(arrayOf("image/*")) },
                onPickOutputFolder = { outputFolderLauncher.launch(null) },
                onPasswordChanged = viewModel::onPasswordInputChanged,
                onApplyPassword = { viewModel.applyPasswordNow(recordHistory = true) },
                onSelectHistory = viewModel::selectPasswordFromHistory,
                onRemoveHistory = viewModel::removePasswordFromHistory,
                onBatchOverwriteChanged = viewModel::setBatchOverwriteExisting,
                onStartBatchSave = {
                    showSettingsSheet = false
                    viewModel.startBatchSave()
                }
            )
        }
    }

    state.overwritePrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = { viewModel.resolveOverwritePrompt(overwrite = false, renameDuplicate = false) },
            title = { Text("同名ファイルが存在します") },
            text = { Text("「${prompt.targetFileName}」は保存先に既に存在します。どうしますか？") },
            confirmButton = {
                TextButton(onClick = { viewModel.resolveOverwritePrompt(overwrite = true, renameDuplicate = false) }) {
                    Text("上書き保存")
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { viewModel.resolveOverwritePrompt(overwrite = false, renameDuplicate = true) }) {
                        Text("別名で保存")
                    }
                    TextButton(onClick = { viewModel.resolveOverwritePrompt(overwrite = false, renameDuplicate = false) }) {
                        Text("キャンセル")
                    }
                }
            }
        )
    }

    state.batchProgress?.let { progress ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("一括保存中...") },
            text = {
                Column {
                    Text("${progress.current} / ${progress.total}")
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = progress.fileName,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = {
                            if (progress.total > 0) progress.current.toFloat() / progress.total else 0f
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.cancelBatchSave() }) {
                    Text("キャンセル")
                }
            }
        )
    }
}

@Composable
private fun PhotoViewerPage(
    bitmap: Bitmap,
    onTap: () -> Unit
) {
    val currentOnTap by androidx.compose.runtime.rememberUpdatedState(onTap)
    AndroidView(
        factory = { ctx ->
            PhotoView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                minimumScale = 1.0f
                mediumScale = 2.0f
                maximumScale = 5.0f
                setOnViewTapListener { _, _, _ -> currentOnTap() }
            }
        },
        modifier = Modifier.fillMaxSize(),
        update = { view ->
            // Guard against resetting zoom/pan when unrelated state recomposes.
            if (view.tag !== bitmap) {
                view.setImageBitmap(bitmap)
                view.tag = bitmap
            }
        }
    )
}

@Composable
private fun TopOverlayBar(
    pageIndex: Int,
    totalCount: Int,
    fileName: String,
    showOriginal: Boolean,
    onToggleCompare: () -> Unit,
    onShare: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Surface(color = OverlayBarColor, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = fileName,
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (showOriginal) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "元画像",
                            color = Color.Black,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .background(Color(0xFFFFD54F), RoundedCornerShape(4.dp))
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }
                Text(
                    text = "${pageIndex + 1} / $totalCount",
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelSmall
                )
            }

            IconButton(
                onClick = onToggleCompare,
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = if (showOriginal) Color(0x55FFD54F) else Color.Transparent,
                    contentColor = if (showOriginal) Color(0xFFFFD54F) else Color.White
                )
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_compare),
                    contentDescription = "元画像と比較"
                )
            }
            IconButton(onClick = onShare) {
                Icon(
                    painter = painterResource(R.drawable.ic_share),
                    contentDescription = "共有",
                    tint = Color.White
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(
                    painter = painterResource(R.drawable.ic_tune),
                    contentDescription = "設定",
                    tint = Color.White
                )
            }
        }
    }
}

@Composable
private fun BottomOverlayBar(
    currentPage: Int,
    totalCount: Int,
    isSaving: Boolean,
    hasOutputFolder: Boolean,
    onJumpToPage: (Int) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onSave: () -> Unit
) {
    var sliderDragging by remember { mutableStateOf(false) }
    var sliderValue by remember(currentPage) { mutableFloatStateOf(currentPage.toFloat()) }

    Surface(color = OverlayBarColor, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            if (totalCount > 1) {
                Slider(
                    value = if (sliderDragging) sliderValue else currentPage.toFloat(),
                    onValueChange = {
                        sliderDragging = true
                        sliderValue = it
                    },
                    onValueChangeFinished = {
                        val target = sliderValue.roundToInt().coerceIn(0, totalCount - 1)
                        sliderDragging = false
                        onJumpToPage(target)
                    },
                    valueRange = 0f..(totalCount - 1).toFloat(),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onPrev,
                        enabled = currentPage > 0
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_prev),
                            contentDescription = "前の画像",
                            tint = if (currentPage > 0) Color.White else Color.Gray
                        )
                    }
                    Text(
                        text = if (sliderDragging) {
                            "${sliderValue.roundToInt() + 1} / $totalCount"
                        } else {
                            "${currentPage + 1} / $totalCount"
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    IconButton(
                        onClick = onNext,
                        enabled = currentPage < totalCount - 1
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_next),
                            contentDescription = "次の画像",
                            tint = if (currentPage < totalCount - 1) Color.White else Color.Gray
                        )
                    }
                }

                Button(
                    onClick = onSave,
                    enabled = !isSaving
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("保存中")
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_save),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (hasOutputFolder) "保存" else "保存先設定")
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyStateContent(
    password: String,
    inputFolderName: String?,
    onPickFolder: () -> Unit,
    onPickSingleImage: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "CPMaskViewer",
            color = Color.White,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (inputFolderName != null) {
                "「$inputFolderName」に画像が見つかりませんでした"
            } else {
                "画像フォルダまたは単一画像を選択してください"
            },
            color = Color.White.copy(alpha = 0.75f),
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onPickFolder,
            modifier = Modifier.fillMaxWidth(0.75f)
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_folder),
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("フォルダを開く")
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onPickSingleImage,
            modifier = Modifier.fillMaxWidth(0.75f)
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_image),
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("単一画像を開く")
        }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onOpenSettings) {
            Text("パスワード・保存先設定（現在: $password）")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsSheetContent(
    state: ViewerUiState,
    onPickInputFolder: () -> Unit,
    onPickSingleImage: () -> Unit,
    onPickOutputFolder: () -> Unit,
    onPasswordChanged: (String) -> Unit,
    onApplyPassword: () -> Unit,
    onSelectHistory: (String) -> Unit,
    onRemoveHistory: (String) -> Unit,
    onBatchOverwriteChanged: (Boolean) -> Unit,
    onStartBatchSave: () -> Unit
) {
    val focusManager = LocalFocusManager.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 20.dp, vertical = 8.dp)
    ) {
        Text(
            text = "設定",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(16.dp))

        // Input source
        Text("入力元", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onPickInputFolder,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_folder),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("フォルダ選択", maxLines = 1)
            }
            OutlinedButton(
                onClick = onPickSingleImage,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_image),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("単一画像", maxLines = 1)
            }
        }
        state.inputFolderName?.let {
            Text(
                text = if (state.singleImageMode) "単一画像モード" else "現在: $it (${state.imageEntries.size}件)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        Spacer(Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))

        // Password
        Text("パスワード", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = state.passwordInput,
                onValueChange = onPasswordChanged,
                singleLine = true,
                placeholder = { Text("例: SAMPLE") },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        onApplyPassword()
                        focusManager.clearFocus()
                    }
                ),
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    onApplyPassword()
                    focusManager.clearFocus()
                }
            ) {
                Text("適用")
            }
        }
        if (state.hasUnsupportedPasswordChars) {
            Text(
                text = "※ 英字(A〜Z)以外の文字は内部で0として扱われます",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        if (state.passwordHistory.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "履歴（タップで適用 / ×で削除）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                state.passwordHistory.forEach { item ->
                    AssistChip(
                        onClick = {
                            onSelectHistory(item)
                            focusManager.clearFocus()
                        },
                        label = { Text(item) },
                        trailingIcon = {
                            Text(
                                text = "×",
                                modifier = Modifier
                                    .clickable { onRemoveHistory(item) }
                                    .padding(horizontal = 4.dp)
                            )
                        }
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))

        // Output & batch save
        Text("保存先・一括保存", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        OutlinedButton(
            onClick = onPickOutputFolder,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = state.outputFolderName?.let { "保存先: $it" } ?: "保存先フォルダを選択",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (state.imageEntries.size > 1) {
            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onBatchOverwriteChanged(!state.batchOverwriteExisting) }
            ) {
                Checkbox(
                    checked = state.batchOverwriteExisting,
                    onCheckedChange = onBatchOverwriteChanged
                )
                Text(
                    text = "同名の既存ファイルを上書きする",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Button(
                onClick = onStartBatchSave,
                enabled = state.outputFolderUri != null && state.batchProgress == null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("フォルダ内の全${state.imageEntries.size}件を一括保存")
            }
        }

        Spacer(Modifier.height(20.dp))
    }
}