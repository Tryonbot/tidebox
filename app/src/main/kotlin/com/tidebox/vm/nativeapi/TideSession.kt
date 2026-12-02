package com.tidebox.vm.nativeapi

import android.content.Context
import com.tidebox.vm.core.BootSequence
import com.tidebox.vm.core.TidePaths
import com.tidebox.vm.data.GuestPropertyBuilder
import com.tidebox.vm.data.LinkerConfigBuilder
import com.tidebox.vm.data.RomManifest
import java.io.File

/**
 * 一次启动会话：按 BootSequence 推进各阶段。
 *
 * 阶段 1-4（清单/解包/属性/linker）是纯宿主逻辑，可独立完成；
 * 阶段 5-8 依赖 native 运行层。native 不可用时，这里明确停在阶段 4 并报告原因，
 * 不伪造"已启动"状态。
 */
class TideSession(private val ctx: Context, private val instanceId: String) {
    data class StageReport(val code: String, val ok: Boolean, val message: String)

    private val done = LinkedHashSet<String>()
    private var running = false

    fun completed(): Set<String> = done.toSet()
    val isRunning: Boolean get() = running

    private fun pass(code: String, message: String): StageReport {
        done.add(code)
        return StageReport(code, true, message)
    }

    private fun fail(code: String, message: String): StageReport = StageReport(code, false, message)

    /**
     * 准备阶段：清单入库、系统树就位、属性、linker 配置。
     * @param manifest 已体检通过的清单
     * @param densityDpi 显示密度
     */
    fun prepare(manifest: RomManifest, densityDpi: Int, width: Int, height: Int): List<StageReport> {
        val reports = mutableListOf<StageReport>()

        // 1) ingest
        reports += if (manifest.runnable)
            pass("ingest", "清单体检通过：${manifest.summary()}")
        else
            return listOf(fail("ingest", "清单体检未通过"))

        // 2) unpack：系统树必须由 RomUnpacker 落盘并校验，这里核对状态
        val sysRoot = TidePaths.systemRoot(ctx, manifest.id)
        if (sysRoot.isDirectory && sysRoot.list()?.isNotEmpty() == true) {
            reports += pass("unpack", "系统树已就位：${sysRoot.absolutePath}")
        } else {
            return reports + fail("unpack", "系统树尚未解包或校验未通过")
        }

        // 3) property
        val propContent = GuestPropertyBuilder().build(manifest, densityDpi, width, height)
        GuestPropertyBuilder().writeTo(TidePaths.guestProperties(ctx, instanceId), propContent)
        reports += pass("property", "私有属性已生成（${propContent.lines().size - 1} 项）")

        // 4) linker
        LinkerConfigBuilder().writeTo(TidePaths.linkerConfig(ctx, instanceId), sysRoot, manifest.abi)
        reports += pass("linker", "linker 命名空间配置已生成")

        return reports
    }

    /**
     * 启动阶段：依赖 native 运行层。
     * native 不可用时明确失败，停在阶段 4。
     */
    fun launch(manifest: RomManifest): List<StageReport> {
        val reports = mutableListOf<StageReport>()

        if (!TideNative.available) {
            reports += fail("binder", "native 运行层不可用：${TideNative.unavailableReason()}")
            return reports
        }

        val instDir = TidePaths.instanceDir(ctx, instanceId).absolutePath
        val sysRoot = TidePaths.systemRoot(ctx, manifest.id).absolutePath
        val prop = TidePaths.guestProperties(ctx, instanceId).absolutePath
        val linker = TidePaths.linkerConfig(ctx, instanceId).absolutePath
        val gpu = TidePaths.socket(ctx, instanceId, "gpu").absolutePath
        val input = TidePaths.socket(ctx, instanceId, "input").absolutePath

        // 5) binder：用真实注册服务数校验，不靠布尔占位
        if (!TideNative.binderReady(instDir)) {
            reports += fail("binder", "私有 Binder 域建立失败")
            return reports
        }
        val serviceCount = TideNative.serviceCount()
        if (serviceCount <= 0) {
            reports += fail("binder", "Binder 域无已注册服务：${TideNative.diagnostics().takeLast(200)}")
            return reports
        }
        reports += pass("binder", "私有 Binder 域就绪：$serviceCount 个实例内服务（不接触宿主 servicemanager）")

        // 6) system_server：startServer 同时建立属性/图形/输入/设备桥端点
        val started = TideNative.startServer(instDir, sysRoot, prop, linker, gpu, input)
        if (!started) {
            // diagnostics() 末尾固定附加 property 快照，其最后一行形如 "(total N properties)"，
            // 那不是失败原因。真正的失败标记在 "--- property snapshot ---" 之前的 native 诊断段，
            // 进程内兼容层用 "inproc:" 前缀，fork+exec 旧式用 "exec failed" 等关键词。
            val diag = TideNative.diagnostics()
            val core = diag.substringBefore("--- property snapshot ---")
            val reason = core.lines().firstOrNull {
                it.contains("inproc:") && (
                    it.contains("失败") || it.contains("冲突") || it.contains("终止") ||
                    it.contains("不足") || it.contains("无法") || it.contains("回退") ||
                    it.contains("结论") || it.contains("未完成")
                )
            } ?: core.lines().firstOrNull {
                it.contains("guest artifact missing") || it.contains("exec failed") ||
                    it.contains("chmod failed") || it.contains("exec status pipe failed") ||
                    it.contains("failed") || it.contains("missing") || it.contains("alloc failed")
            } ?: core.lines().lastOrNull { it.isNotBlank() }
                ?: "未知原因"
            reports += fail("server", "system_server 未拉起：$reason（端点链路已就绪）")
            return reports
        }
        running = true
        reports += pass("server", "system_server 已启动（${if (TideNative.serverAlive()) "进程存活" else "进程状态待确认"}）")

        // 7) surface：据实回报帧序号，0 表示尚无真实帧，不编造帧数
        val seq = TideNative.frameSeq()
        reports += pass("surface", if (seq > 0)
            "合成链路已出画：收到客体帧序号 $seq"
        else
            "gpu.sock 通道就绪，等待客体首帧（当前帧序号 0，未编造）")

        // 8) devices：回报真实绑定的桥端点
        val bridges = TideNative.deviceBridges().lines().filter { it.contains("bound") }
        reports += pass("devices", "设备桥已绑定 ${bridges.size} 个端点：${bridges.joinToString(" ") { it.substringBefore("=") }}")
        return reports
    }

    /** 完整 native 诊断全文（含 inproc 全序列 + property 快照），供 UI 逐行呈现真实卡点。 */
    fun nativeDiagnostics(): String = if (TideNative.available) TideNative.diagnostics() else ""

    fun stop() {
        if (TideNative.available && running) TideNative.stopServer()
        running = false
    }
}
