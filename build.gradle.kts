plugins {
    id("com.android.library") version "9.5.3" apply false
    id("com.android.application") version "9.5.3" apply false
    // 適用はしない: Kotlin は AGP の組み込み機能でコンパイルする。ここではそのバージョンを決める
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
}
