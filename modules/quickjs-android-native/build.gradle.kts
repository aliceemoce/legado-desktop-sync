plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.script.quickjs.nativebridge"
    compileSdk = 36
    ndkVersion = "25.1.8937393"

    defaultConfig {
        minSdk = 24
        ndk {
            // 与 app splits 对齐: 只编 arm64-v8a + armeabi-v7a, x86 系不再编译
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    lint {
        checkDependencies = true
        // x86_64 ABI 是刻意决策: 与 :app splits 对齐, 只编 arm64-v8a + armeabi-v7a
        disable += "ChromeOsAbiSupport"
    }
}
