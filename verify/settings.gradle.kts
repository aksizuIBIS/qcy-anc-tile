// Android SDK が無い環境での検証用: プロトコルの単体テストと、Android コード全体の型チェック。
// android.jar の代わりに Robolectric の android-all (Android 15 のフレームワーク) にコンパイルする。
pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { mavenCentral() } }
rootProject.name = "qcy-anc-verify"
