pluginManagement {
    repositories {
        // 官方源优先: aliyun gradle-plugin 在 GitHub Actions 出口 502 会直接中断插件解析
        google()
        gradlePluginPortal()
        mavenCentral()
        maven {
            url = uri("https://mykmp-cn-shanghai.devops.aliyuncs.com/packages/api/protocol/maven/1585-release-a6wqiz")
            credentials {
                username = "5a59cbcd-8eca-4d13-bfef-b2524c554e8b"
                password = "6udwdad)zZp1"
            }
        }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/central") }
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven {
            url = uri("https://mykmp-cn-shanghai.devops.aliyuncs.com/packages/api/protocol/maven/1585-release-a6wqiz")
            credentials {
                username = "5a59cbcd-8eca-4d13-bfef-b2524c554e8b"
                password = "6udwdad)zZp1"
            }
        }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/central") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "legado-build-logic"
