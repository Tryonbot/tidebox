/*
 * TideBox 进程内兼容层（clean-room）
 *
 * 与 fork+exec 路线彻底不同：本模块在同一个进程内 dlopen 客体 APEX 的
 * libart.so，解析 JNI_CreateJavaVM，尝试在隔离的 linker namespace 中创建
 * 客体 VM 并加载客体 framework。dlopen 只需 mmap PROT_EXEC（app_data_file
 * 允许），不经 execve，从根上绕开 Android 10+ 的 W^X 限制。
 *
 * 这是"学 VerseBox 原理"的方向：宿主进程内加载客体运行时 + 私有 Binder /
 * property / 图形 / 输入桥，而不是起一个独立客体进程。
 *
 * 每一步结果通过回调 write diag，绝不伪造成功。
 */
#ifndef TIDE_INPROCESS_H
#define TIDE_INPROCESS_H

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 尝试在进程内启动客体运行时。
 *
 * @param apex_root   已展开的 APEX 根（<root>/system/apex），其下
 *                    com.android.art/lib64/libart.so 为客体 ART
 * @param framework   客体 framework.jar 所在目录
 * @param diag        诊断回调（每行一条）
 * @param opaque      diag 回调透传上下文
 * @return 1 表示客体 VM 成功创建并进入就绪；0 表示失败（原因已写入 diag）
 */
int tide_inprocess_boot(
        const char *apex_root,
        const char *framework,
        void (*diag)(const char *line, void *opaque),
        void *opaque);

#ifdef __cplusplus
}
#endif
#endif /* TIDE_INPROCESS_H */
