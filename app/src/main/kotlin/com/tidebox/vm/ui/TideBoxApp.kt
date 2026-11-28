package com.tidebox.vm.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.tidebox.vm.data.ImageStore
import com.tidebox.vm.data.VmEngine
import com.tidebox.vm.data.VmProfile

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TideBoxApp() {
    val context = LocalContext.current
    val store = remember { ImageStore(context) }
    val profiles = remember { mutableStateListOf<VmProfile>().apply { addAll(store.load()) } }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun persist() = store.save(profiles.toList())

    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val target = store.imageDir(context).resolve("android17.img")
        runCatching {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }.onSuccess {
            val profile = VmProfile(
                id = "android17",
                imagePath = target.absolutePath,
                imageBytes = target.length(),
                imageSource = VmProfile.SOURCE_LOCAL,
                state = VmProfile.STATE_READY,
            )
            profiles.removeAll { it.id == profile.id }
            profiles.add(profile)
            persist()
        }.onFailure {
            android.util.Log.w("TideBox", "复制镜像失败", it)
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Tide Box") }) },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { pickImage.launch(arrayOf("application/octet-stream", "application/zip", "image/*")) },
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text("导入系统镜像") },
            )
        },
    ) { inner ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner),
        ) {
            if (profiles.isEmpty()) {
                EmptyState()
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(profiles, key = { it.id }) { profile ->
                        VmCard(
                            profile = profile,
                            onStart = {
                                VmEngine.start(context, profile)
                                    .onSuccess { status ->
                                        val text = when (status) {
                                            is VmEngine.Status.Preparing -> status.message
                                            else -> "已提交启动"
                                        }
                                        scope.launch { snackbar.showSnackbar(text) }
                                    }
                                    .onFailure {
                                        scope.launch { snackbar.showSnackbar(it.message ?: "启动失败") }
                                    }
                            },
                        )
                    }
                    item { Spacer(Modifier.height(96.dp)) }
                }
            }
        }
    }
}

@Composable
private fun EmptyState() {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("还没有虚拟机", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "系统镜像不随应用分发，点右下角导入你自己准备好的 Android 17 镜像。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun VmCard(profile: VmProfile, onStart: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(profile.name, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (profile.state == VmProfile.STATE_READY) "镜像就绪 · ${profile.imageBytes / (1024 * 1024)} MB"
                    else "缺少系统镜像",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onStart) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                Text("启动")
            }
        }
    }
}
