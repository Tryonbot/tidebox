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
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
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
import com.tidebox.vm.data.BootPlan
import com.tidebox.vm.data.RomImporter
import com.tidebox.vm.data.RomPackage
import com.tidebox.vm.data.RomRestorer
import com.tidebox.vm.data.RomStore
import com.tidebox.vm.ui.theme.TideBoxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = RomStore(this)
        setContent { TideBoxTheme { TideBoxHome(store) } }
    }
}

private fun fmtGb(bytes: Long): String = when {
    bytes <= 0L -> "未知"
    bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
    else -> String.format("%d MB", bytes / 1024 / 1024)
}

private fun queryName(store: RomStore, uri: Uri): String = try {
    store.resolver().query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: "rom.zip"
} catch (t: Throwable) {
    "rom.zip"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TideBoxHome(store: RomStore) {
    var pkg by remember { mutableStateOf(store.loadPackage()) }
    var logs by remember { mutableStateOf(listOf<String>()) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val importer = remember { RomImporter(store) }
    val restorer = remember { RomRestorer(store) }
    var picked by remember { mutableStateOf<Uri?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) {
            logs = logs + "已取消选择"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            busy = true
            picked = uri
            val name = queryName(store, uri)
            logs = logs + "选中：" + name
            try {
                val result = withContext(Dispatchers.IO) {
                    importer.scan(uri, name) { line -> logs = logs + line }
                }
                store.savePackage(result)
                pkg = result
                logs = logs + "体检结论：" + BootPlan.nextStep(result)
            } catch (t: Throwable) {
                logs = logs + "入库失败：" + (t.message ?: t.javaClass.simpleName)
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
                        "私有运行时 · ROM 嵌入式，不是虚拟机",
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
            val p = pkg
            if (p == null) {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("还没有 ROM", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text(
                            "选一个 ROM 包（zip，里面是 system 文件树和系统 APK）。Tide Box 不下载、不内置 ROM，方向也不是 img 镜像开机。",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(p.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, modifier = Modifier.weight(1f))
                            Box(
                                Modifier
                                    .background(
                                        if (p.state == RomPackage.STATE_READY) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.error,
                                        CircleShape,
                                    )
                                    .size(8.dp),
                            )
                        }
                        Text(
                            p.archiveName + " · " + fmtGb(p.totalBytes),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "文件 " + p.fileCount + " · 系统文件 " + p.systemFileCount + " · 系统 APK " + p.apkCount,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            check(p.hasFramework, "framework") + "   " +
                                check(p.hasBin, "system/bin") + "   " + check(p.hasArt, "ART"),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text("启动链路", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        BootPlan.stages(p).forEach { s ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier
                                        .background(
                                            if (s.done) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.surfaceVariant,
                                            CircleShape,
                                        )
                                        .size(6.dp),
                                )
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        s.index.toString() + ". " + s.name,
                                        fontSize = 13.sp,
                                        fontWeight = if (s.done) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                    Text(
                                        s.detail,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            val target = pkg
            if (target != null && target.state == RomPackage.STATE_READY) {
                Button(
                    onClick = {
                        val u = picked
                        if (u == null) {
                            logs = logs + "请重新选择一次 ROM 包（需要文件读权限句柄）"
                            picker.launch(arrayOf("*/*"))
                            return@Button
                        }
                        scope.launch {
                            busy = true
                            logs = logs + "开始恢复系统树…"
                            try {
                                val r = withContext(Dispatchers.IO) {
                                    restorer.restore(u, target) { line -> logs = logs + line }
                                }
                                val updated = target.copy(
                                    restored = r.mismatched == 0,
                                    restoredFiles = r.files,
                                    verifiedFiles = r.verified,
                                    restoreRoot = r.rootPath,
                                    restoreSeconds = r.elapsedMs / 1000,
                                )
                                store.savePackage(updated)
                                pkg = updated
                                logs = logs + BootPlan.nextStep(updated)
                            } catch (t: Throwable) {
                                logs = logs + "恢复失败：" + (t.message ?: t.javaClass.simpleName)
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (target.restored) "重新恢复系统树（M2）" else "恢复系统树到私有目录（M2）")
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
                    Text("扫描中…")
                } else {
                    Text(if (pkg == null) "选择 ROM 包" else "换一个 ROM 包")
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
                "M2 恢复层：系统树落盘 + 逐文件 SHA-256 回读校验。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun check(ok: Boolean, name: String): String = (if (ok) "✓ " else "✗ ") + name
