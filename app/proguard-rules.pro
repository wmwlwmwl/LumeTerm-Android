# R8 规则：只保留反射 / JNI / 协议约定的名字，其余交给 R8。

# --- JSch：按类名字符串反射实例化（com.jcraft.jsch.bc.* 在 Android 上走 BC 路径） ---
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
# SftpRemote 反射临时关闭 posix-rename 扩展，禁止覆盖上传需要保留字段名
-keepclassmembers class com.jcraft.jsch.ChannelSftp {
    private boolean extension_posix_rename;
}

# --- BouncyCastle：JSch 的 bc.* 桥接直接调用这些类；Provider 经 META-INF/services 反射 ---
-keep class org.bouncycastle.crypto.** { *; }
-keep class org.bouncycastle.pqc.** { *; }
-keep class org.bouncycastle.jcajce.** { *; }
-keep class org.bouncycastle.jce.** { *; }
-dontwarn org.bouncycastle.**

# --- Termux terminal-emulator：JNI 回调/签名依赖类名方法名 ---
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }

# --- Sora Editor TextMate / tm4e：Gson 反射反序列化，R8 不能把模型类标成 abstract 或混淆字段 ---
-keep class org.eclipse.tm4e.languageconfiguration.internal.model.** { *; }
-keep class io.github.rosemoe.sora.langs.textmate.registry.model.** { *; }
-keep class io.github.rosemoe.sora.langs.textmate.registry.reader.LanguageDefinitionReader$LanguageDefinitionList { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn org.eclipse.tm4e.**
-dontwarn org.snakeyaml.**

# --- joni（TextMate 正则引擎）：R8 枚举拆箱会破坏 QuantifierNode 静态初始化，高亮线程 NPE 闪退 ---
-keep class org.joni.** { *; }
-dontwarn org.joni.**
-dontwarn org.jcodings.**
