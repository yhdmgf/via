# 混淆/裁剪总开关在 app/build.gradle.kts 的 release.buildTypes 里
-dontwarn **

-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,Exceptions,InnerClasses,EnclosingMethod

# ---- LSPatch 补丁核心：全部按名字反射调用，一个类都不能少 ----
-keep class org.lsposed.** { *; }
-keep class com.wind.meditor.** { *; }
-keep class pxb.android.** { *; }
-keep class com.android.apksig.** { *; }
-keep class com.android.tools.build.apkzlib.** { *; }
-keep class com.android.tools.build.bundletool.** { *; }
-keep class com.beust.jcommander.** { *; }
-keep class com.google.common.** { *; }
-keep class com.google.flatbuffers.** { *; }

# ---- Shizuku：AIDL + 反射拿 shell 权限 ----
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class android.content.pm.IPackageManager$Stub { *; }

# ---- 自己的代码：类名保留（崩溃日志才好读），成员可以裁剪 ----
-keepnames class com.bvp.patcher.** { *; }
-keep class com.bvp.patcher.App { *; }

# 这些第三方库可能被类名反射查找：保留名字（仍允许裁剪）
-keepnames class org.bouncycastle.** { *; }
-keepnames class org.apache.** { *; }
-keepnames class com.beagle.** { *; }
-keepnames class com.google.** { *; }
-keepnames class javax.annotation.** { *; }

# 协程 / viewBinding 常规保留
-keepclassmembers class * extends androidx.viewbinding.ViewBinding { <init>(...); }
-dontwarn kotlinx.coroutines.**
