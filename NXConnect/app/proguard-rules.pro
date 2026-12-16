# 默认不混淆；保留协议模型类以便调试
-keep class com.nxwa.nxconnect.data.** { *; }

# JSch 与 BouncyCastle 通过反射/类名动态加载加密实现（如 Ed25519 / XDH）
-keep class com.jcraft.jsch.** { *; }
-keep class org.bouncycastle.crypto.** { *; }
-dontwarn org.bouncycastle.**
