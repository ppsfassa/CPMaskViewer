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

@Composable
fun MainScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    
    // UI State
    var folderUri by remember { mutableStateOf<Uri?>(null) }
    var imageFiles by remember { mutableStateOf<List<DocumentFile>>(emptyList()) }
    var currentIndex by remember { mutableIntStateOf(0) }
    var password by remember { mutableStateOf("SAMPLE") }
    
    // Image Loading State
    var glbitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isLoading by remember { mutableStateOf(false) }

    val processor = remember { CPMaskProcessor() }

    // Function to load and process image
    fun loadAndProcessImage() {
        if (imageFiles.isEmpty()) return
        val file = imageFiles.getOrNull(currentIndex) ?: return
        
        isLoading = true
        scope.launch {
            try {
                val bitmap = loadBitmapFromUri(context, file.uri)
                if (bitmap != null) {
                    val processed = processor.processImage(bitmap, password)
                     glbitmap = processed
                } else {
                    Toast.makeText(context, "画像の読み込みに失敗しました", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(context, "エラーが発生しました: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                isLoading = false
            }
        }
    }

    // Load when index or force reload changes (we call this explicitly on button press or navigation)
    LaunchedEffect(currentIndex) {
        if (imageFiles.isNotEmpty()) {
            loadAndProcessImage()
        }
    }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            folderUri = it
            // Persist permission (optional but good practice)
            try {
                context.contentResolver.takePersistableUriPermission(it, 
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                // Ignore if already granted or failed
            }
            
            // List files
            scope.launch {
                isLoading = true
                val docs = listImagesInFolder(context, it)
                imageFiles = docs
                currentIndex = 0
                isLoading = false
                if (docs.isNotEmpty()) {
                    loadAndProcessImage()
                } else {
                    Toast.makeText(context, "画像が見つかりません", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            // --- Control Panel ---
            Column(modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)) {
                
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { launcher.launch(null) }) {
                        Text("フォルダを開く")
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("パスワード") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { loadAndProcessImage() }) {
                        Text("更新")
                    }
                }
                
                if (imageFiles.isNotEmpty()) {
                    Text(
                        text = "[${currentIndex + 1}/${imageFiles.size}] ${imageFiles[currentIndex].name}",
                        modifier = Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    Text(
                        text = "画像を選択してください",
                        modifier = Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            // --- Image Viewer ---
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .background(Color.DarkGray)
                    .padding(4.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isLoading) {
                    CircularProgressIndicator(color = Color.White)
                } else {
                    glbitmap?.let { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Image",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                    }
                }
            }
            
            // --- Navigation Buttons ---
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                Button(
                    onClick = { 
                        if (imageFiles.isNotEmpty()) {
                            currentIndex = (currentIndex - 1 + imageFiles.size) % imageFiles.size
                        }
                    },
                    enabled = imageFiles.isNotEmpty()
                ) {
                    Text("< 前へ")
                }

                Button(
                    onClick = { 
                        if (imageFiles.isNotEmpty()) {
                            currentIndex = (currentIndex + 1) % imageFiles.size
                        }
                    },
                    enabled = imageFiles.isNotEmpty()
                ) {
                    Text("次へ >")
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