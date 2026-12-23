# R8 规则：只保留反射 / JNI / 协议约定的名字，其余交给 R8。

# --- JSch：按类名字符串反射实例化（com.jcraft.jsch.bc.* 在 Android 上走 BC 路径） ---
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**

# --- BouncyCastle：JSch 的 bc.* 桥接直接调用这些类；Provider 经 META-INF/services 反射 ---
-keep class org.bouncycastle.crypto.** { *; }
-keep class org.bouncycastle.pqc.** { *; }
-keep class org.bouncycastle.jcajce.** { *; }
-keep class org.bouncycastle.jce.** { *; }
-dontwarn org.bouncycastle.**

# --- Termux terminal-emulator：JNI 回调/签名依赖类名方法名 ---
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }
