# TideBox 保留 JNI 契约类，避免 native 符号被裁剪
-keep class com.tidebox.vm.nativeapi.TideNative { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
