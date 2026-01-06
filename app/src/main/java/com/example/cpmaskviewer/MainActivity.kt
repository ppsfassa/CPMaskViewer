package com.example.cpmaskviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import com.example.cpmaskviewer.ui.theme.CPMaskViewerTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import android.os.Environment
import java.io.OutputStream
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.viewinterop.AndroidView
import com.github.chrisbanes.photoview.PhotoView

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CPMaskViewerTheme {
                MainScreen()
            }
        }
    }
}
fun overwriteBitmapToUri(context: Context, bitmap: Bitmap, uri: Uri) {
    try {
        // "rwt" モード（読み書き・切り詰め）でストリームを開く
        context.contentResolver.openOutputStream(uri, "rwt")?.use { outputStream ->
            // PNG形式で上書き
            val success = bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)
            if (success) {
                Toast.makeText(context, "上書き保存しました", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "圧縮に失敗しました", Toast.LENGTH_SHORT).show()
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
        Toast.makeText(context, "上書きに失敗しました: ${e.message}", Toast.LENGTH_SHORT).show()
    }
}

fun saveBitmapToSelectedFolder(context: Context, bitmap: Bitmap, folderUri: Uri, fileName: String) {
    try {
        val root = DocumentFile.fromTreeUri(context, folderUri) ?: return

        // 元のファイル名の拡張子を .png に変えて重複を避ける（またはそのまま使用）
        val baseName = fileName.substringBeforeLast(".")
        val finalFileName = "${baseName}.png"

        // 指定フォルダ内にファイルを新規作成
        val newFile = root.createFile("image/png", finalFileName)

        newFile?.uri?.let { uri ->
            context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)
                Toast.makeText(context, "保存しました: $finalFileName", Toast.LENGTH_SHORT).show()
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
        Toast.makeText(context, "保存に失敗しました", Toast.LENGTH_SHORT).show()
    }
}
@Composable
fun MainScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE) }

    // --- State管理 ---
    var imageFiles by remember { mutableStateOf<List<DocumentFile>>(emptyList()) }
    var password by remember {
        mutableStateOf(prefs.getString("saved_password", "SAMPLE") ?: "SAMPLE")
    }

    // スワイプの状態管理
    val pagerState = rememberPagerState(pageCount = { imageFiles.size })

    // 画像の状態
    var glbitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    val processor = remember { CPMaskProcessor() }

    // ★ フォルダ管理用のURI
    var inputFolderUri by remember { mutableStateOf<Uri?>(null) }
    var outputFolderUri by remember { mutableStateOf<Uri?>(null) }

    // パスワード保存
    LaunchedEffect(password) {
        prefs.edit().putString("saved_password", password).apply()
    }

    // 画像処理関数
    fun loadAndProcessImage(index: Int) {
        if (imageFiles.isEmpty()) return
        val file = imageFiles.getOrNull(index) ?: return
        isLoading = true
        scope.launch {
            try {
                val bitmap = loadBitmapFromUri(context, file.uri)
                if (bitmap != null) {
                    glbitmap = processor.processImage(bitmap, password)
                }
            } finally {
                isLoading = false
            }
        }
    }

    LaunchedEffect(pagerState.currentPage, imageFiles, password) {
        if (imageFiles.isNotEmpty()) {
            loadAndProcessImage(pagerState.currentPage)
        }
    }

    // ★ 入力フォルダ選択ランチャー
    val inputLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            inputFolderUri = it
            try {
                context.contentResolver.takePersistableUriPermission(it,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {}

            scope.launch {
                isLoading = true
                val docs = listImagesInFolder(context, it)
                imageFiles = docs
                if (docs.isNotEmpty()) {
                    pagerState.scrollToPage(0)
                    loadAndProcessImage(0)
                }
                isLoading = false
            }
        }
    }

    // ★ 出力フォルダ選択ランチャー
    val outputLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            outputFolderUri = it
            try {
                context.contentResolver.takePersistableUriPermission(it,
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (e: SecurityException) {}
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            // --- 上部コントロールパネル ---
            Column(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // ★ 入力フォルダボタン
                    Button(onClick = { inputLauncher.launch(null) }) {
                        Text("入力フォルダ")
                    }
                    Spacer(Modifier.width(8.dp))
                    // ★ 保存先フォルダ選択ボタン
                    Button(
                        onClick = { outputLauncher.launch(null) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (outputFolderUri == null) Color.Gray else MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(if (outputFolderUri == null) "保存先を選択" else "保存先:OK")
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("パスワード") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                }

                if (imageFiles.isNotEmpty()) {
                    Text(
                        text = "[${pagerState.currentPage + 1}/${imageFiles.size}] ${imageFiles.getOrNull(pagerState.currentPage)?.name}",
                        modifier = Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            // --- 画像ビューアー (PhotoView使用) ---
            Box(
                modifier = Modifier.weight(1f).fillMaxSize().background(Color.DarkGray),
                contentAlignment = Alignment.Center
            ) {
                if (imageFiles.isEmpty()) {
                    Text("画像を選択してください", color = Color.White)
                } else {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        pageSpacing = 16.dp,
                        userScrollEnabled = !isLoading
                    ) { page ->
                        if (page == pagerState.currentPage) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                if (isLoading) {
                                    CircularProgressIndicator(color = Color.White)
                                } else {
                                    glbitmap?.let { bmp ->
                                        AndroidView(
                                            factory = { ctx ->
                                                PhotoView(ctx).apply {
                                                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                                                }
                                            },
                                            modifier = Modifier.fillMaxSize(),
                                            update = { view -> view.setImageBitmap(bmp) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // --- 下部ナビゲーション兼保存エリア ---
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${pagerState.currentPage + 1} / ${imageFiles.size}")

                Button(
                    onClick = {
                        val currentFile = imageFiles.getOrNull(pagerState.currentPage)
                        if (glbitmap != null && outputFolderUri != null && currentFile != null) {
                            saveBitmapToSelectedFolder(
                                context = context,
                                bitmap = glbitmap!!,
                                folderUri = outputFolderUri!!,
                                fileName = currentFile.name ?: "image.png"
                            )
                        } else if (outputFolderUri == null) {
                            Toast.makeText(context, "保存先フォルダを選択してください", Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = glbitmap != null && !isLoading
                ) {
                    Text("指定場所に保存")
                }
            }
        }
    }
}

suspend fun listImagesInFolder(context: Context, treeUri: Uri): List<DocumentFile> = withContext(Dispatchers.IO) {
    val root = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext emptyList()
    val exts = listOf("png", "jpg", "jpeg", "bmp", "webp")
    
    // Note: listFiles() can be slow on large directories
    root.listFiles()
        .filter { file ->
            val name = file.name?.lowercase() ?: ""
            file.isFile && exts.any { name.endsWith(".$it") }
        }
        .sortedBy { it.name }
}

suspend fun loadBitmapFromUri(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
    var inputStream: InputStream? = null
    try {
        inputStream = context.contentResolver.openInputStream(uri)
        BitmapFactory.decodeStream(inputStream)
    } catch (e: Exception) {
        null
    } finally {
        inputStream?.close()
    }
}