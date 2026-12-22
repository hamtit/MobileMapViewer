plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.hamtit.mapviewer.sample"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.hamtit.mapviewer.sample"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = version.toString()
    }
    buildTypes {
        // ライブラリが R8 を通しても動くことを確かめるため。配布しないのでデバッグ鍵で署名する
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        allWarningsAsErrors.set(providers.gradleProperty("werror").isPresent)
    }
}

dependencies {
    // CI では、リリースする aar そのものを使ってビルドできることも確かめる (settings.gradle.kts を参照)
    if (providers.gradleProperty("packagedRepository").isPresent) implementation("io.github.hamtit:mobile-map-viewer:$version@aar")
    else implementation(project(":mobile-map-viewer"))
}
