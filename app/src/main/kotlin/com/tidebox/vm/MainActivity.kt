package com.tidebox.vm

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tidebox.vm.data.ImageImporter
import com.tidebox.vm.data.ImageStore
import com.tidebox.vm.data.VmEngine
import com.tidebox.vm.data.VmProfile
import com.tidebox.vm.ui.theme.TideBoxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = ImageStore(this)
        setContent { TideBoxTheme { TideBoxHome(store) } }
    }
}

private fun fmt(bytes: Long): String = when {
    bytes <= 0L -> "—"
    bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
    else -> String.format("%d MB", bytes / 1024 / 1024)
}

private fun queryName(store: ImageStore, uri: Uri): String = try {
    store.resolver().query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: "image"
} catch (t: Throwable) {
    "image"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TideBoxHome(store: ImageStore) {
    var profile by remember { mutableStateOf(store.loadProfile()) }
    var logs by remember { mutableStateOf(listOf<String>()) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val importer = remember { ImageImporter(store) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) {
            logs = logs + "已取消选择"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            busy = true
            val name = queryName(store, uri)
            logs = logs + "选中：" + name
            try {
                val result = withContext(Dispatchers.IO) {
                    importer.import(uri) { line -> logs = logs + line }
                }
                store.saveProfile(result)
                profile = result
                logs = logs + "镜像就绪，可以启动"
            } catch (t: Throwable) {
                logs = logs + "导入失败：" + (t.message ?: t.javaClass.simpleName)
            } finally {
                busy = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = {
                Column {
                    Text("Tide Box", fontWeight = FontWeight.Bold)
                    Text(
                        "Android 17 虚拟机 · 本地镜像",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            })
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val p = profile
            if (p == null) {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("还没有虚拟机", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text(
                            "自己准备好的系统镜像（.img / .raw，或整包 zip）选进来就能建实例，Tide Box 不提供下载。",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(p.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text(
                            "镜像 " + fmt(p.imageBytes) + " · " +
                                if (p.kind == VmProfile.KIND_ZIP) "zip 解包" else "裸镜像" +
                                " · " + p.cpuCores + " 核 / " + p.memoryMb + " MB",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            p.imagePath.substringAfterLast('/'),
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        Button(
                            onClick = {
                                val status = VmEngine.start(p, store)
                                logs = logs + "启动：" + status.label + " · " + status.detail
                                if (status.ok) {
                                    store.updateState(VmProfile.STATE_READY)
                                    profile = store.loadProfile()
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("启动虚拟机") }
                    }
                }
            }

            Button(
                onClick = { picker.launch(arrayOf("*/*")) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("处理中…")
                } else {
                    Text(if (profile == null) "选择系统镜像" else "重新导入镜像")
                }
            }

            if (logs.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            RoundedCornerShape(14.dp),
                        )
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("运行日志", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        TextButton(onClick = { logs = emptyList() }) { Text("清空", fontSize = 12.sp) }
                    }
                    logs.takeLast(40).forEach { line ->
                        Text(line, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Text(
                "当前版本：镜像导入 + 体检 + 实例参数落盘；执行层（无 root 的 QEMU 方案）下一版接入。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
