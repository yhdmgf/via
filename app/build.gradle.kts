plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bvp.patcher"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bvp.patcher"
        minSdk = 28
        targetSdk = 34
        versionCode = 9
        versionName = "2.8"
    }

    buildFeatures {
        viewBinding = true
    }

    buildTypes {
        release {
            // R8：裁剪 + 混淆 + 优化（规则见 proguard-rules.pro）
            isMinifyEnabled = true
            isShrinkResources = false   // 资源都很小，且动态取用，先不精简
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/*.kotlin_module",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }
}

// lspatch-cli.jar 内置了一份 guava 的 ListenableFuture，
// 和 androidx 传递来的 com.google.guava:listenablefuture:1.0 占位包重名，排除后者
configurations.configureEach {
    exclude(group = "com.google.guava", module = "listenablefuture")
    // material / guava 会带入 error_prone 与 checkerframework 注解，jar 里已经有一份
    exclude(group = "com.google.errorprone", module = "error_prone_annotations")
    exclude(group = "org.checkerframework", module = "checker-qual")
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Shizuku：用于静默安装生成的 APK
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // LSPatch 补丁核心（命令行 fat jar，内含 apkzlib / manifest-editor / 默认签名 / 各架构 liblspatch.so）
    implementation(files("libs/lspatch-cli.jar"))

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
}