pluginManagement {
    repositories {
        google()
        // Maven Central は Google のミラーを優先する (repo1.maven.org より安定しているため)。
        // ミラーに無いもの (公開直後など) は次の mavenCentral() から取る
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "GoogleMavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Maven Central は Google のミラーを優先する (repo1.maven.org より安定しているため)。
        // ミラーに無いもの (公開直後など) は次の mavenCentral() から取る
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "GoogleMavenCentralMirror" }
        mavenCentral()
        // CI だけで使う: 作った aar をリリースと同じ配置で置いたディレクトリ
        providers.gradleProperty("packagedRepository").orNull?.let { path ->
            ivy(uri(path)) {
                patternLayout { artifact("v[revision]/[artifact]-[revision](-[classifier]).[ext]") }
                metadataSources { artifact() }
                content { includeModule("io.github.hamtit", "mobile-map-viewer") }
            }
        }
    }
}

rootProject.name = "MobileMapViewer"
include(":mobile-map-viewer")
include(":sample")
