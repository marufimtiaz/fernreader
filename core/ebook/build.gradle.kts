plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

// C-131: MOBI (MOBI 6 and KF8: .mobi, .azw, .azw3) and FB2 (.fb2, .fb2.zip, .fbz) on the Kotlin side: format sniffing,
// DRM/KFX/Topaz/print-replica rejection, metadata, cover, identity, and each section's markup as foliate-js's converters
// (reader-web/vendor/foliate-js/mobi.js, fb2.js) produce it, for the search index and the page counts. Rendering is the
// converters' job in the WebView; this module never renders.
kotlin {
    androidLibrary {
        namespace = "app.fernreader.core.ebook"
        compileSdk = 37
        minSdk = 26
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    }
    jvm { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common { group("jvmShared") { withJvm(); withCompilations { it.target.platformType == org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm } } }
    }
    sourceSets {
        commonMain.dependencies {
            api(project(":core:epub")) // RandomAccessSource, ZipReader, XmlTree, TextExtractor, BookIdentity
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        jvmTest.dependencies { implementation(libs.serialization.json) } // reads the golden section texts
    }
}

// C-131 test books (tools/gen_ebooks.py: deterministic, standard library only), shared with core:data's and core:search's tests.
val testEbooksDir = layout.buildDirectory.dir("test-ebooks")
val generateTestEbooks by tasks.registering(Exec::class) {
    val script = rootProject.layout.projectDirectory.file("tools/gen_ebooks.py").asFile
    inputs.file(script)
    outputs.dir(testEbooksDir)
    commandLine("python3", "-I", script.absolutePath, testEbooksDir.get().asFile.absolutePath)
}
tasks.withType<Test>().configureEach {
    dependsOn(generateTestEbooks)
    systemProperty("ebooks.dir", testEbooksDir.get().asFile.absolutePath)
    // the section texts foliate-js's converters give for those books (reader-web test/ebook.test.ts writes it)
    systemProperty("ebooks.golden", rootProject.layout.projectDirectory.file("bridge/fixtures/ebooks/text.json").asFile.absolutePath)
    systemProperty("fullcorpus.dir", rootProject.layout.projectDirectory.dir("corpus").asFile.absolutePath)
}
