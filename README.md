# MobileMapViewer

Android アプリに地図を表示するライブラリです。他の地図エンジンやネイティブコード (JNI) を使わず、Kotlin と Android 標準の Canvas・OpenGL ES 3 だけで描画するので、ABI ごとの `.so` が増えません。外部の依存ライブラリはありません (Kotlin 標準ライブラリのみ)。Android 8.0 (API 26) 以降向けです。

地図データは既定で [OpenFreeMap](https://openfreemap.org) のベクタータイルを使います (API キー不要)。

- 移動・拡大縮小・回転・傾き (最大 60 度)、立体の建物
- 地名の言語の指定
- 地面に置く円、タップした場所の取得、画面と緯度経度の変換
- スタイル (MapLibre 形式の JSON の一部) とタイルの配信元の差し替え
- 静止中は何も描画しない

## 使い方

`MapView` は普通の `View` です。画面の表示・非表示に合わせて `onResume()`・`onPause()` を、使い終わったら `destroy()` を呼んでください。操作とコールバックはすべてメインスレッドです。

`onPause()` の間は、見えていた範囲の地面と地名だけを残してメモリを空けます。タイルは `onResume()` で読み直すので、`installCache` を使わない場合は再び通信します。

```kotlin
import io.github.hamtit.mapviewer.*

class MapActivity : Activity() {
    private lateinit var map: MapView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        MapView.installCache(applicationContext)   // 任意: タイルを端末にキャッシュする
        map = MapView(this)
        map.moveTo(LatLon(35.6812, 139.7671), zoom = 15.0)
        map.circles = listOf(MapCircle(radius = 300.0, strokeColor = Color.BLUE, center = LatLon(35.6812, 139.7671)))
        map.onTap = { place -> println("${place.lat}, ${place.lon}") }
        map.load(language = "ja") { loaded -> if (!loaded) println("タイルの配信アドレスを取得できませんでした") }
        setContentView(map)
    }

    override fun onStart() { super.onStart(); map.onResume() }
    override fun onStop() { map.onPause(); super.onStop() }
    override fun onDestroy() { map.destroy(); super.onDestroy() }
}
```

Compose では `AndroidView({ map }, Modifier.fillMaxSize())` で置けます。動く例は [sample](sample/src/main/kotlin/io/github/hamtit/mapviewer/sample/MainActivity.kt) にあります。

### 出典の表示 (必須)

地図データの利用条件として、`MapSource.attribution` (既定では `© OpenFreeMap © OpenMapTiles © OpenStreetMap contributors`) を地図の上か近くに表示してください。ライブラリは表示しません。

### 主な API

| API | 内容 |
|---|---|
| `load(source, language)` / `load(style, source)` | 地図の読み込みを始める。言語の既定は端末の言語。失敗後の再試行や、表示中の切り替えにも使える。結果はタイルを要求できる状態になったかどうかで、地図が初めて画面に出たときは `onShown` が呼ばれる (`MapView` ごとに 1 回だけで、読み込み直しでは呼ばれない) |
| `moveTo` / `animateTo` | 場所と拡大率を変える (すぐに / 滑らかに) |
| `turn` / `animateTurn` | 向きと傾きを変える (すぐに / 滑らかに) |
| `center`・`zoom`・`bearing`・`pitch`・`bounds` | 今の視点と、見えている範囲 |
| `circles` | 地面に置く円。`center` を省くと、地図を動かしても画面の中央に留まる |
| `circleFill` | 中央の円が画面に収まるかどうか |
| `toScreen` / `toPlace` | 緯度経度と画面上の位置の変換。`onCamera` と組み合わせて、自前の View を地図の場所に重ねられる |
| `zoomAtCenter` | `true` にすると、指の位置ではなく画面の中央を基準に拡大縮小する (中央にピンを固定する画面向け) |
| `onCamera`・`onGesture`・`onZoom`・`onTilt`・`onRest`・`onShown`・`onTap` | コールバック |

マーカーや線を描く API はありません。`toScreen` で View を重ねてください。

`MapView.installCache` は Android 標準の `HttpResponseCache` をアプリ全体に設定します。アプリの他の `HttpURLConnection` の通信にも効くため、自動では呼びません。

### タイルとスタイルの差し替え

```kotlin
val source = MapSource(tileJson = "https://tiles.example.com/planet", attribution = "© …")
map.load(source)
```

- タイルは [OpenMapTiles](https://openmaptiles.org) のスキーマ、最大ズーム 14、HTTPS で配信されている必要があります。TileJSON と違うホストからタイルを配信する場合は `tileHosts` で許可してください。
- スタイルは `MapStyle(json, sprite, icons)` で渡します。同梱のスタイルが使う範囲の式だけに対応し、それ以外は例外になります。文字は端末のフォントで描きます。

## 依存関係への追加

[リリース](https://github.com/hamtit/MobileMapViewer/releases) に aar を添付しています。Gradle なら ivy リポジトリとしてリリースから直接取れます。

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        ivy("https://github.com/hamtit/MobileMapViewer/releases/download") {
            patternLayout { artifact("v[revision]/[artifact]-[revision](-[classifier]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("io.github.hamtit", "mobile-map-viewer") }
        }
    }
}

// build.gradle.kts
dependencies { implementation("io.github.hamtit:mobile-map-viewer:<バージョン>@aar") }
```

`INTERNET` 権限と、OpenGL ES 3.0 が必要という宣言は、ライブラリのマニフェストから自動で加わります。

## 通信とプライバシー

表示中の範囲のタイルが配信元 (既定では tiles.openfreemap.org) に要求されます。それ以外の通信はしません。タイルの配信アドレスを `SharedPreferences` (`mobile_map_viewer`) に保存します。

## 仕組み

視点の計算・建物の陰影・地名の見え方は [MapLibre](https://maplibre.org) に合わせています。タイルの解読、地面の描画、建物の立体化、地名の配置は別スレッドで行い、操作中は GPU が描画済みの地面と建物を動かすだけです。

## 開発

JDK 17 以上と Android SDK (Platform 36) を使います。

```sh
./gradlew :mobile-map-viewer:testDebugUnitTest                # テスト
./gradlew -Pwerror :mobile-map-viewer:lintRelease             # 警告をエラーにした lint
./gradlew :sample:installDebug                                # サンプルアプリ
```

### バージョンとリリース

バージョンは `gradle.properties` の `version` だけで決まります。上げて `main` にマージすると、CI (`.github/workflows/ci.yml`) が `v<version>` のタグと GitHub のリリース (aar・ソースの jar・SHA256SUMS) を作ります。同じバージョンのタグを手で push しても同じようにリリースされます (タグと `gradle.properties` が食い違うと失敗します)。

CI は PR と `main` への push のたびに、警告をエラーにしたコンパイルと lint、ビルドとテスト、aar の中身 (ライセンス・スタイル・Java 17 のクラス) の確認、その aar を使った R8 込みのサンプルのビルドを行います。

## 謝辞

- [OpenFreeMap](https://github.com/hyperknot/openfreemap-styles): 同梱のスタイル (Liberty) とアイコン。地名の言語などを変えています
- [MapLibre GL JS](https://github.com/maplibre/maplibre-gl-js) (BSD-3-Clause): 視点・操作・建物・地名の挙動の参考
- [earcut](https://github.com/mapbox/earcut) (ISC): 屋根の三角形分割の考え方の参考
- 地図データ: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors、[OpenMapTiles](https://openmaptiles.org)

## ライセンス

BSD-3-Clause ([LICENSE](LICENSE))。MapLibre のライセンスの表示は [LICENSE-maplibre](LICENSE-maplibre)、同梱のスタイルとアイコンのライセンスは [LICENSE.md](mobile-map-viewer/src/main/assets/mobile-map-viewer/LICENSE.md) にあります。どれも aar に入っています。
