plugins { id("com.android.application") }

// Two flavours so one release build gives the APK size delta of the PDFium binding (pdfium minus bare).
android {
    namespace = "spike.pdf"
    compileSdk = 37
    defaultConfig {
        applicationId = "spike.pdf"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }
    flavorDimensions += "engine"
    productFlavors {
        create("pdfium") { dimension = "engine" }
        create("bare") { dimension = "engine"; applicationIdSuffix = ".bare" }
    }
    splits { abi { isEnable = true; reset(); include("arm64-v8a", "x86_64"); isUniversalApk = false } }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // The app already ships coroutines; the binding uses them without declaring the dependency (R8 missing classes).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    "pdfiumImplementation"("io.legere:pdfiumandroid:2.0.3") // Apache-2.0 binding; bundles PDFium (BSD-3-Clause)
}
