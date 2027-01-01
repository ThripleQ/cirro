import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.serialization)
    alias(libs.plugins.androidx.baselineprofile)
}

/**
 * 提交数 = versionCode（理由见 [android.defaultConfig] 那一段注释）。
 *
 * ⚠️ **必须用 `providers.exec` 而不是 `ProcessBuilder`**：项目开了配置缓存，配置期
 * 直接起进程会被 Gradle 判为不支持（`Starting an external process ... is unsupported`），
 * 整个构建直接红 —— `providers.exec` 是它认可的那条路。
 *
 * ⚠️ CI 上必须 `fetch-depth: 0`（两个 workflow 都已配）：浅克隆下这条命令只会返回 1，
 * 于是又退回「所有包同号」—— 而且**看不出来**，只有装包时才发现装不上。
 */
val commitCount: Int = runCatching {
    providers.exec {
        commandLine("git", "rev-list", "--count", "HEAD")
        workingDir = rootDir
    }.standardOutput.asText.get().trim().toIntOrNull()
}.getOrNull() ?: 1

/**
 * 版本名：CI 从 tag 传入（`-PversionName=0.4.8-beta.1`），本地构建退回最近一次发布的版本。
 *
 * 以前 tag 与这里各写一遍，忘了改一处就会发出「tag 叫 v0.4.7、装到手机上显示 0.4.6」的包
 * （release workflow 只能 warning，拦不住）。现在唯一事实源是 tag。
 */
val versionNameOverride: String = providers.gradleProperty("versionName").getOrElse("0.4.8-beta.4")

android {
    compileSdk = libs.versions.compileSdk.get().toInt()
    namespace = "com.thripleq.cirro"
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.thripleq.cirro"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // versionCode = 仓库提交数（见脚本末尾的 [commitCount]）。
        //
        // 手机只认这个数的**大小**：相同/更低直接 INSTALL_FAILED_VERSION_DOWNGRADE。
        // 写死 1 的话每个 release 包都同号 —— 分不清装的是哪一版，也没法回退。
        //
        // 用提交数而**不是** CI 的 run_number：同一个 commit 上本地打的包与 CI 打的包
        // 必须**同号**，否则先装 CI 版再装本地版就是降级、装不上，而「本机包与 CI 包
        // 可以互相覆盖」正是仓库里那份 keystore 的意义（见 [signingConfigs]）。
        // 拿不到 git（源码包 / PATH 里没有）就退回 1，别让构建挂掉。
        versionCode = commitCount
        versionName = versionNameOverride
        vectorDrawables.useSupportLibrary = true

        // libnetease is compiled without curl; the app installs an OkHttp
        // transport over JNI at runtime (see jni_glue.c / CirroTransport).
        externalNativeBuild {
            cmake {
                arguments += listOf("-DNE_USE_CURL=OFF")
                // Build only what the app ships. Without an explicit target AGP
                // builds every target in the CMake project, dragging libnetease's
                // CLI and test executables into the APK build (13 extra sources
                // per ABI). `netease` comes along as a link dependency.
                targets += "cirro_jni"
            }
        }
    }

    signingConfigs {
        // 固定 debug keystore（仓库里的 app/debug.keystore）：AGP 默认会**每台机器
        // 各自生成**一份，于是本机装的 APK 与 CI 产出的 APK 签名不同 —— 手机上装
        // CI 版会直接报 INSTALL_FAILED_UPDATE_INCOMPATIBLE（必须先卸载，丢数据）。
        // debug key 无安全价值（store/key 密码固定 android、别名 androiddebugkey），
        // 把它签进仓库是官方推荐做法，release 签名配置仍不在仓库里。
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }

        // release 复用同一把 keystore（**故意为之**，自用项目）：
        // 1. 2026-10-07 nume → Cirro 改名时换了 applicationId，手机上按「新 App」首装，
        //    旧 nume 卸不卸都行（不卸则共存）。此后 Cirro 自身升级仍须同 key，否则
        //    INSTALL_FAILED_UPDATE_INCOMPATIBLE —— 必须卸载才装得上，歌单缓存、
        //    登录态全丢。同 key 才能就地覆盖升级。
        // 2. APK 不进 Play，没有「debug key 不被市场接受」的问题。
        // 3. keystore 本来就在仓库里（见上面注释），CI 无需额外 secret 也能签出
        //    可安装的 release 包 —— 否则 CI 只能产出 unsigned，装了没意义。
        create("release") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            // Local debug only ever runs on the arm64 device; skipping the other
            // two ABIs removes most of the native compile time.
            ndk { abiFilters += "arm64-v8a" }
        }
        release {
            // 没这行，assembleRelease 产出的是 `app-release-unsigned.apk` —— 根本
            // 装不上（adb install 直接 INSTALL_PARSE_FAILED_NO_CERTIFICATES）。
            signingConfig = signingConfigs.getByName("release")
            // Release stays ABI-complete.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget = JvmTarget.fromTarget("17")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            // Builds libnetease (submodule) without curl + our JNI glue as one
            // shared lib. See src/main/cpp/CMakeLists.txt.
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging.resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

// Room 把每条迁移后的表结构导出成 app/schemas/<version>.json，CI 里随构建产物归档。
// 有了它才能写迁移测试（MigrationTestHelper 拿它当基准），也才能在评审里看出
// 「ALTER TABLE 写的列与实体是否一致」。
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation(libs.kotlinx.coroutines.android)

    // core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)

    // Compose UI / Material 3
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // lifecycle + navigation
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    // type-safe navigation serializer
    implementation(libs.kotlinx.serialization.json)

    // media playback (Media3)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)

    // networking — the Kotlin/OkHttp layer that replaces libnetease's curl
    implementation(libs.okhttp)

    // 开放平台扫码登录：本地生成登录二维码位图
    implementation(libs.zxing.core)

    // image loading
    implementation(libs.coil.compose)

    // shimmer placeholders (skeleton loading)
    implementation(libs.compose.shimmer)

    // persistence — Room offline cache for collection metadata + tracks
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // frame-jank telemetry (JankStats; logs in debug, hook for prod reporting)
    implementation(libs.androidx.metrics.performance)

    // cold-start splash (back-ports the Android 12 splash to API 26+)
    implementation(libs.androidx.core.splashscreen)

    // HTTP logging (activated only in debug via BuildConfig.DEBUG; must be on all
    // variants because CirroTransport in :main references it)
    implementation(libs.okhttp.logging.interceptor)

    // debug-only diagnostics (auto-installed via its own ContentProvider)
    debugImplementation(libs.leakcanary)

    // dependency injection (Hilt)
    implementation(libs.dagger.hilt.android)
    ksp(libs.dagger.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)
    // Hilt 2.59.2 bundles a kotlin-metadata-jvm that tops out at metadata 2.3.0;
    // Kotlin 2.4.x emits 2.4.0 metadata and would abort the processor. Bump the
    // metadata reader explicitly until a Hilt release tracks Kotlin 2.4.
    ksp("org.jetbrains.kotlin:kotlin-metadata-jvm:2.4.10")

    // Baseline Profile generation (macrobenchmark driven; see :baselineprofile).
    baselineProfile(project(":baselineprofile"))

    // ---- 单元测试（JVM，不需要设备）----
    // 只测**纯解析**：JSON → 领域对象。这批判据过去全靠探针实测 + 真机看，一条都没被
    // 固化；改一个键名或漏读一个字段，表现是「徽标时有时无」这类静默错误，不崩、难查。
    // 见 app/src/test/.../core/repo/ 下的 Test。
    testImplementation(libs.junit)
    // 必须**显式**挂真实现：android.jar 里的 org.json 是空壳（方法体 throw），
    // 不挂这份任何 JSONObject 调用都会抛 "not mocked"。
    testImplementation(libs.json)
    testImplementation(libs.truth)
}

// Emit Compose compiler stability/skippability reports + metrics into build/ for
// perf analysis (which composables are restartable/skippable, which classes are unstable).
composeCompiler {
    reportsDestination = layout.buildDirectory.dir("compose-reports")
    metricsDestination = layout.buildDirectory.dir("compose-metrics")
    // 白名单见文件头注释：只声明确实不可变的模型，抵消 List 字段造成的 unstable。
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
}