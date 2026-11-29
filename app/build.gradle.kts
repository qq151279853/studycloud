import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
}

// 调试包的服务端地址从 local.properties 读（不进版本库）：
//   studycloud.apiBaseUrl=http://172.16.1.9:5080
//   studycloud.adminUrl=http://172.16.1.9:5173
// 不配则用模拟器访问宿主机的 10.0.2.2。真机测试改这两行即可，不用改代码。
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val debugApiBaseUrl = localProperties.getProperty("studycloud.apiBaseUrl") ?: "http://10.0.2.2:5080"
val debugAdminUrl = localProperties.getProperty("studycloud.adminUrl") ?: "http://10.0.2.2:5173"

// 生产包的服务端地址。默认指向正式环境，换环境打包不用改代码：
//   gradlew assembleRelease -Pstudycloud.releaseApiBaseUrl=http://staging.example.com
// 后台与 API 同域（/ 发静态页，/api 走后端），所以两个地址默认同一个。
val releaseApiBaseUrl = (findProperty("studycloud.releaseApiBaseUrl") as String?)
    ?: localProperties.getProperty("studycloud.releaseApiBaseUrl")
    ?: "http://tv.ygj365.cn"
val releaseAdminUrl = (findProperty("studycloud.releaseAdminUrl") as String?)
    ?: localProperties.getProperty("studycloud.releaseAdminUrl")
    ?: releaseApiBaseUrl

// 签名材料只从 local.properties 读（不进版本库）：
//   studycloud.storeFile=../studycloud-release.jks
//   studycloud.storePassword=…  studycloud.keyAlias=…  studycloud.keyPassword=…
// 没配就出未签名包，由外部用 apksigner 补签。
val releaseStoreFile = localProperties.getProperty("studycloud.storeFile")
    ?.let(rootProject::file)
    ?.takeIf { it.exists() }

android {
    namespace = "com.studycloud.tv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.studycloud.tv"
        // EncryptedSharedPreferences 要求 API 23+（见开发文档 5.4 的兼容性风险）
        minSdk = 23
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = localProperties.getProperty("studycloud.storePassword")
                keyAlias = localProperties.getProperty("studycloud.keyAlias")
                keyPassword = localProperties.getProperty("studycloud.keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // 模拟器访问宿主机用 10.0.2.2；真机改成局域网 IP
            buildConfigField("String", "API_BASE_URL", "\"$debugApiBaseUrl\"")
            // 家长后台地址，登录页以二维码展示
            buildConfigField("String", "ADMIN_URL", "\"$debugAdminUrl\"")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
            buildConfigField("String", "API_BASE_URL", "\"$releaseApiBaseUrl\"")
            buildConfigField("String", "ADMIN_URL", "\"$releaseAdminUrl\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        // 依赖升级提示与 targetSdk 提示留给人工决策，不阻断构建；
        // 真正会在设备上出问题的（NewApi、WorkManager 初始化、TV banner）保持为错误。
        warningsAsErrors = false
        disable += setOf("GradleDependency", "OldTargetApi", "UnusedAttribute", "DataExtractionRules")
        abortOnError = true
    }
}

dependencies {
    implementation(project(":core-gate"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 登录页的后台二维码，纯本地生成
    implementation("com.google.zxing:core:3.5.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
