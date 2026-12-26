import com.xuncorp.spw.workshop.gradle.PluginPermission
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.compose.compiler)
    id("java-library")
    id("org.jetbrains.kotlin.kapt")
    alias(libs.plugins.jetbrains.kotlin.jvm)
    alias(libs.plugins.jetbrains.kotlin.plugin.serialization)
    id("com.xuncorp.spw.workshop")
}

group = "com.codex.aimix"
version = "0.8.5"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

dependencies {
    // Kotlin 标准库
    compileOnly(kotlin("stdlib"))

    // SPW Workshop API
    project(":api").let {
        compileOnly(it)
        kapt(it)
    }

    compileOnly("net.java.dev.jna:jna:5.17.0")
    implementation("com.microsoft.onnxruntime:onnxruntime_gpu:1.24.3")
    implementation("com.github.wendykierp:JTransforms:3.1")

//     实际开发中应该使用下面的依赖
//    compileOnly(libs.spw.workshop.api)
//    kapt(libs.spw.workshop.api)
}

// 插件元数据配置
spmod {
    PluginClass = "com.codex.aimix.MainPlugin"
    PluginId = "local.codex.ai-automix-prototype"
    PluginName = "AI 智能衔接原型"
    PluginDescription = "本地三模型强拍对齐与双轨交叉淡化（实验）"
    PluginVersion = "0.8.5"
    PluginProvider = "Codex"
    PluginHasConfig = true
    PluginPermissions = listOf(PluginPermission.LIBRARY_READ,PluginPermission.CLASS_TRANSFORM)
}
































