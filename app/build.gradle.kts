plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

import java.util.Properties
import java.io.File
import java.io.FileInputStream

// versionName 读根目录 VERSION；versionCode 发版时手动 +1
val lumetermVersionName: String = rootProject.file("VERSION").takeIf { it.exists() }?.readText()?.trim().orEmpty()
    .ifBlank { "0.1.0" }

// 本地：android/keystore/key.properties（勿提交）
// CI：环境变量 LUMETERM_STORE_FILE / LUMETERM_STORE_PASSWORD / LUMETERM_KEY_ALIAS / LUMETERM_KEY_PASSWORD
val keystorePropertiesFile = rootProject.file("keystore/key.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        load(FileInputStream(keystorePropertiesFile))
    }
}

fun propOrEnv(propKey: String, envKey: String): String? =
    keystoreProperties.getProperty(propKey)?.trim()?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.trim()?.takeIf { it.isNotBlank() }

val storeFilePath = propOrEnv("storeFile", "LUMETERM_STORE_FILE")
val storePasswordValue = propOrEnv("storePassword", "LUMETERM_STORE_PASSWORD")
val keyAliasValue = propOrEnv("keyAlias", "LUMETERM_KEY_ALIAS")
val keyPasswordValue = propOrEnv("keyPassword", "LUMETERM_KEY_PASSWORD")

// 相对路径一律相对 android/ 工程根，不要相对 app/
val releaseStoreFile: File? = storeFilePath?.let { path ->
    val candidate = File(path)
    if (candidate.isAbsolute) {
        candidate
    } else {
        rootProject.layout.projectDirectory.file(path).asFile
    }
}

val placeholderPasswords = setOf(
    "改成你的仓库密码",
    "改成你的密钥密码",
    "你的仓库密码",
    "你的密钥密码",
)

val hasReleaseSigning = releaseStoreFile != null &&
    releaseStoreFile.exists() &&
    !storePasswordValue.isNullOrBlank() &&
    !keyAliasValue.isNullOrBlank() &&
    !keyPasswordValue.isNullOrBlank() &&
    storePasswordValue !in placeholderPasswords &&
    keyPasswordValue !in placeholderPasswords

if (!hasReleaseSigning) {
    logger.warn(
        "Release signing NOT applied. " +
            "storeFile='$storeFilePath' resolved='${releaseStoreFile?.absolutePath}' " +
            "exists=${releaseStoreFile?.exists()} root=${rootProject.projectDir}",
    )
} else {
    logger.lifecycle("Release signing enabled: ${releaseStoreFile!!.absolutePath}")
}

android {
    namespace = "com.wmwlwmwl.lumeterm"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wmwlwmwl.lumeterm"
        minSdk = 26
        targetSdk = 35
        versionCode = 14
        versionName = lumetermVersionName
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                // 注意：不要写成 storePassword = storePassword（会把自己赋给自己）
                storeFile = releaseStoreFile
                storePassword = storePasswordValue
                keyAlias = keyAliasValue
                // PKCS12 通常 store/key 同一密码；以 storePassword 为准更稳
                keyPassword = storePasswordValue
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        // jsch 与 bcprov 都带 multi-release OSGI manifest（versions/9、versions/15），通配排除冲突
        resources.excludes += "META-INF/versions/*/OSGI-INF/MANIFEST.MF"
        // bcprov 的 PQC 测试向量与 x509 诊断文案（~1.3MB）；JSch 的 bc.* 桥接只用 crypto.signers/digests/crypto
        resources.excludes += "org/bouncycastle/pqc/crypto/picnic/**"
        resources.excludes += "org/bouncycastle/x509/*Messages*.properties"
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3:1.3.0")
    implementation("androidx.compose.ui:ui:1.7.4")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("sh.calvin.reorderable:reorderable-android:3.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    // JSch 2.x 的 ed25519/ed448/X25519 在 Android（java.version=0，<15）走 com.jcraft.jsch.bc.* 路径，必须显式引入 BC
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    implementation("com.github.mwiede:jsch:2.28.7")
    implementation("commons-net:commons-net:3.13.0")
    implementation(platform("io.github.rosemoe:editor-bom:0.23.7"))
    implementation("io.github.rosemoe:editor")
    implementation("io.github.rosemoe:language-textmate")
    implementation("com.github.Termux.Termux-app:terminal-emulator:v0.119.0-beta.3")
    implementation("com.github.Termux.Termux-app:terminal-view:v0.119.0-beta.3")
    debugImplementation("androidx.compose.ui:ui-tooling:1.7.4")
    testImplementation(kotlin("test"))
    testImplementation("org.json:json:20260814")
}
