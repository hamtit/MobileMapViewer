import com.android.build.gradle.tasks.BundleAar

plugins {
    id("com.android.library")
    `maven-publish`
}

android {
    namespace = "io.github.hamtit.mapviewer"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        // CI の lint では -Pwerror を付けて警告をエラーにする
        warningsAsErrors = providers.gradleProperty("werror").isPresent
        // 新しい版が出ただけで CI が落ちないようにする
        disable += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable")
    }
    publishing { singleVariant("release") { withSourcesJar() } }
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        allWarningsAsErrors.set(providers.gradleProperty("werror").isPresent)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // android.jar の org.json は JVM テストでは動かないスタブ
    testImplementation("org.json:json:20261213")
}

// ライセンスを aar とソースの jar に入れる (地図のスタイルのライセンスは assets にある)
val licenses = rootProject.files("LICENSE", "LICENSE-maplibre")
tasks.withType<BundleAar>().configureEach { from(licenses) { into("META-INF") } }
tasks.withType<Jar>().matching { it.name == "sourceReleaseJar" }
    .configureEach { from(licenses) { into("META-INF") } }

publishing {
    publications {
        register<MavenPublication>("maven") {
            artifactId = "mobile-map-viewer"
            afterEvaluate { from(components["release"]) }
        }
    }
}
