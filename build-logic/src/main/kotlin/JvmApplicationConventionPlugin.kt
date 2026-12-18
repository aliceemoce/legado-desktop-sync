package io.legado.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.kotlin.dsl.configure
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

class JvmApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.jvm")

        extensions.configure<KotlinJvmProjectExtension> {
            // 本机仅有 Android Studio JBR 21 (无外网 Temurin 21 下载需求), 移除 ADOPTIUM vendor 锁定
            jvmToolchain {
                languageVersion.set(JavaLanguageVersion.of(21))
            }
            compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
        }
    }
}
