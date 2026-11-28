plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

// C-118 / ADR 0002: the PDF engine interface, the PDF locator and the scan-side helpers (identity, titles). No PDF
// library here: the PDFium implementation lives in :app (PdfiumEngine), behind PdfEngine.
kotlin {
    androidLibrary {
        namespace = "app.fernreader.core.pdf"
        compileSdk = 37
        minSdk = 26
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    }
    jvm { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    sourceSets {
        commonMain.dependencies {
            implementation(project(":core:epub")) // RandomAccessSource, sha256Hex, BookIdentity
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        // Generated test PDFs (TestPdfs), shared with core:data's tests and the app's instrumented tests.
        jvmTest { kotlin.srcDir("src/testFixtures/kotlin") }
    }
}
