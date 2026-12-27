import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.library")
}

android {
    namespace = "app.panda.tv.quarkspider"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        minSdk = 22
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    // 均来自宿主 APK 的父 ClassLoader（DexClassLoader 以宿主为 parent），不打包进插件 jar。
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
}

// ---------------------------------------------------------------------------
// 把本模块编译出的 classes 用 build-tools 的 d8 转成 classes.dex，打包成 quark-spider.jar
// （宿主 App 的 `:app:copyQuarkSpiderJar` 会把它复制进 assets）。
// ---------------------------------------------------------------------------
val sdkDir: String = Properties().apply {
    rootProject.file("local.properties").inputStream().use { load(it) }
}.getProperty("sdk.dir")

val quarkSpiderJar = tasks.register("quarkSpiderJar") {
    group = "build"
    description = "把插件类转成 classes.dex 并打包为 quark-spider.jar"
    dependsOn("assembleDebug")
    val classesJar = layout.buildDirectory.file("intermediates/aar_main_jar/debug/syncDebugLibJars/classes.jar")
    val jarOut = layout.buildDirectory.file("quark-spider-jar/quark-spider.jar")
    inputs.file(classesJar)
    outputs.file(jarOut)
    doLast {
        val work = layout.buildDirectory.dir("quark-spider-jar/work").get().asFile
        work.deleteRecursively()
        val dexDir = File(work, "dex").apply { mkdirs() }
        val d8Jar = File(sdkDir, "build-tools/37.0.0/lib/d8.jar")
        val androidJar = File(sdkDir, "platforms/android-37.0/android.jar")
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(
            javaBin, "-cp", d8Jar.absolutePath, "com.android.tools.r8.D8",
            "--release", "--min-api", "22", "--lib", androidJar.absolutePath,
            "--output", dexDir.absolutePath, classesJar.get().asFile.absolutePath,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "d8 失败: $output" }
        val out = jarOut.get().asFile
        out.parentFile.mkdirs()
        ZipOutputStream(FileOutputStream(out)).use { zip ->
            for (f in dexDir.listFiles().orEmpty().sortedBy { it.name }) {
                zip.putNextEntry(ZipEntry(f.name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        println("quark-spider.jar -> " + out.absolutePath)
    }
}
