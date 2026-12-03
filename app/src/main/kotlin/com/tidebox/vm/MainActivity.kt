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
import com.tidebox.vm.core.BootSequence
import com.tidebox.vm.core.TidePaths
import com.tidebox.vm.data.RomImporter
import com.tidebox.vm.data.RomManifest
import com.tidebox.vm.data.RomRegistry
import com.tidebox.vm.data.RomUnpacker
import com.tidebox.vm.nativeapi.GuestLoaderSession
import com.tidebox.vm.nativeapi.TideNative
import com.tidebox.vm.nativeapi.TideSession
import com.tidebox.vm.ui.theme.TideBoxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { TideBoxTheme { TideBoxHome() } }
    }
}

private data class UiState(
    val manifest: RomManifest? = null,
    val unpacked: Boolean = false,
    val completed: Set<String> = emptySet(),
    val logs: List<String> = emptyList(),
    val busy: Boolean = false,
    /** 从磁盘恢复的已导入 ROM 列表（跨 Activity 重建/覆盖安装仍存在）。 */
    val imported: List<RomRegistry.Entry> = emptyList(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TideBoxHome() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    // 磁盘是唯一可信来源：Activity 重建/覆盖安装后仍能从 filesDir 恢复。
    var ui by remember {
        mutableStateOf(UiState(imported = RomRegistry.load(ctx)))
    }
    var pickedUri by remember { mutableStateOf<Uri?>(null) }

    fun log(line: String) { ui = ui.copy(logs = (ui.logs + line).takeLast(240)) }

    fun selectRom(entry: RomRegistry.Entry) {
        ui = ui.copy(
            manifest = entry.manifest,
            unpacked = entry.unpacked,
            completed = emptySet(),
        )
        log("已恢复 ROM：${entry.manifest.id} · 系统树${if (entry.unpacked) "已就位" else "未解包"}")
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) { log("已取消选择"); return@rememberLauncherForActivityResult }
        scope.launch {
            ui = ui.copy(busy = true)
            pickedUri = uri
            val name = queryName(ctx.contentResolver, uri)
            log("选中：$name")
            try {
                val scan = withContext(Dispatchers.IO) { RomImporter { ctx.contentResolver.openInputStream(it) }.scan(uri) }
                log("体检：${scan.manifest.summary()} · zip 条目 ${scan.entryCountInZip}")
                // 清单落盘：这是跨启动恢复的关键，不再只留在内存里。
                withContext(Dispatchers.IO) { RomRegistry.persist(ctx, scan.manifest, scan.rawJson) }
                val fresh = withContext(Dispatchers.IO) { RomRegistry.load(ctx) }
                log("已登记 ROM：${scan.manifest.id}（重启后自动恢复）")
                ui = ui.copy(
                    manifest = scan.manifest,
                    unpacked = RomRegistry.isUnpacked(ctx, scan.manifest.id),
                    completed = emptySet(),
                    imported = fresh,
                    busy = false,
                )
            } catch (t: Throwable) {
                log("入库失败：${t.message ?: t.javaClass.simpleName}")
                ui = ui.copy(busy = false)
            }
        }
    }

    Scaffold(topBar = {
        TopAppBar(title = {
            Column {
                Text("Tide Box", fontWeight = FontWeight.Bold)
                Text("私有 Android 运行时 · 无 QEMU / 无 KVM", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        })
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 已导入 ROM（来自磁盘）：点一下即可恢复，无需重新选 zip / 重新导入
            if (ui.imported.isNotEmpty()) {
                Text("已导入的 ROM", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                ui.imported.forEach { entry ->
                    Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(entry.manifest.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(
                                "${entry.manifest.id} · API ${entry.manifest.apiLevel} · ${entry.manifest.summary()}",
                                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { selectRom(entry) }, enabled = !ui.busy) {
                                    Text("使用此 ROM", fontSize = 12.sp)
                                }
                                Text(
                                    if (entry.unpacked) "系统树已就位，可直接启动" else "系统树未解包",
                                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                )
                            }
                        }
                    }
                }
            }

            val manifest = ui.manifest
            if (manifest == null) {
                IntroCard(onPick = { picker.launch(arrayOf("*/*")) }, busy = ui.busy)
            } else {
                ManifestCard(manifest)
            }

            // 解包按钮：系统树已就位时无需重复解包（避免依赖已失效的 Uri 授权）
            if (manifest != null && !ui.unpacked) {
                Button(
                    onClick = {
                        val u = pickedUri
                        if (u == null) { log("请重新选择 ROM 包（需要读取句柄）"); picker.launch(arrayOf("*/*")); return@Button }
                        scope.launch {
                            ui = ui.copy(busy = true)
                            try {
                                val root = TidePaths.systemRoot(ctx, manifest.id)
                                val r = withContext(Dispatchers.IO) {
                                    RomUnpacker { ctx.contentResolver.openInputStream(it) }
                                        .unpack(u, manifest, root) { line -> log(line) }
                                }
                                val ok = r.mismatched == 0
                                log("校验结论：通过 ${r.verified} · 不一致 ${r.mismatched}")
                                ui = ui.copy(unpacked = ok, busy = false)
                            } catch (t: Throwable) {
                                log("解包失败：${t.message ?: t.javaClass.simpleName}")
                                ui = ui.copy(busy = false)
                            }
                        }
                    },
                    enabled = !ui.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (ui.unpacked) "重新解包并校验系统树" else "解包系统树并逐文件校验") }
            }

            // 启动链路
            if (manifest != null && ui.unpacked) {
                Button(
                    onClick = {
                        scope.launch {
                            ui = ui.copy(busy = true)
                            val session = TideSession(ctx, manifest.id)
                            try {
                                val prep = withContext(Dispatchers.IO) { session.prepare(manifest, 480, 1080, 2400) }
                                prep.forEach { log("${it.code}: ${it.message}") }
                                if (prep.all { it.ok }) {
                                    val launch = withContext(Dispatchers.IO) { session.launch(manifest) }
                                    launch.forEach { log("${it.code}: ${if (it.ok) "✓" else "✗"} ${it.message}") }
                                    // 逐行展开 native 诊断：进程内层的 inproc: 全序列在此可见，
                                    // 不再让 property 快照尾部冒充失败原因。
                                    session.nativeDiagnostics().lines()
                                        .filter { it.isNotBlank() && !it.startsWith("---") }
                                        .forEach { log("  | $it") }
                                    ui = ui.copy(completed = session.completed(), busy = false)
                                } else {
                                    ui = ui.copy(completed = session.completed(), busy = false)
                                }
                            } catch (t: Throwable) {
                                log("启动失败：${t.message ?: t.javaClass.simpleName}")
                                ui = ui.copy(busy = false)
                            }
                        }
                    },
                    enabled = !ui.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("准备并启动私有运行时") }

                // v2 路线：独立进程 + GSI 原生 linker64（LD_CONFIG_FILE 加载器模式）
                Button(
                    onClick = {
                        scope.launch {
                            ui = ui.copy(busy = true)
                            try {
                                val rs = withContext(Dispatchers.IO) {
                                    GuestLoaderSession(ctx, manifest.id).run()
                                }
                                rs.forEach { log("${if (it.ok) "✓" else "✗"} ${it.message}") }
                            } catch (t: Throwable) {
                                log("loader 模式失败：${t.message ?: t.javaClass.simpleName}")
                            }
                            ui = ui.copy(busy = false)
                        }
                    },
                    enabled = !ui.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("loader 模式启动（v2 · 独立进程）") }
            }

            // 阶段列表
            StageList(ui.completed)

            // native 状态提示（诚实）
            NativeStatusCard()

            // 日志
            if (ui.logs.isNotEmpty()) LogCard(ui.logs) { ui = ui.copy(logs = emptyList()) }
        }
    }
}

@Composable
private fun IntroCard(onPick: () -> Unit, busy: Boolean) {
    Card(shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("还没有 ROM", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            Text(
                "选择一个 TideBox ROM zip（内含 tidebox_manifest.json 与 system/ 文件树）。" +
                    "Tide Box 不下载、不内置 ROM。用 tools/pack 把你自己的 Android 17 GSI 打包后导入。",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onPick, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (busy) "扫描中…" else "选择 ROM 包")
            }
        }
    }
}

@Composable
private fun ManifestCard(m: RomManifest) {
    Card(shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(m.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            Text("${m.id} · API ${m.apiLevel} · ${m.abi}", fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(m.summary(), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "${ok(m.hasFramework, "framework")}  ${ok(m.hasBin, "system/bin")}  ${ok(m.hasArt, "ART")}",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("来源：${m.source}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StageList(completed: Set<String>) {
    Card(shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("启动链路（8 阶段）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            BootSequence.STAGES.forEach { s ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.background(
                        if (s.code in completed) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant, CircleShape).size(8.dp))
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("${s.index}. ${s.title}", fontSize = 13.sp,
                            fontWeight = if (s.code in completed) FontWeight.SemiBold else FontWeight.Normal)
                        Text(s.detail, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun NativeStatusCard() {
    val available = TideNative.available
    Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("native 运行层：${if (available) "已打包（libtide_guest.so）" else "未打包"}",
                fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                color = if (available) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            if (available) {
                Text(
                    "协议层已就位：私有 Binder 注册表 + 事务路由、property 按序合并 + ro 保护、" +
                        "图形帧协议、输入回灌、5 路设备桥。CI 每次构建跑 34 项 native 自测。",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "边界：system_server 需客体 AOSP 产物（app_process64/framework），缺失时明确报错，" +
                        "不会伪造『已启动』。这部分由集成方决定。",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    "${TideNative.unavailableReason()}。阶段 1-4（解包/属性/linker）可独立完成。",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LogCard(logs: List<String>, onClear: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f), RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("运行日志", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            TextButton(onClick = onClear) { Text("清空", fontSize = 12.sp) }
        }
        logs.takeLast(240).forEach { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

private fun ok(flag: Boolean, name: String) = (if (flag) "✓ " else "✗ ") + name

private fun queryName(resolver: android.content.ContentResolver, uri: Uri): String = try {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: "rom.zip"
} catch (t: Throwable) { "rom.zip" }
