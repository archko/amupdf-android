import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "cn.archko.pdf.common"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    compileOptions {
        encoding = "UTF-8"
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs.keepDebugSymbols += "*/armeabi-v7a/*.so"
        jniLibs.keepDebugSymbols += "*/arm64-v8a/*.so"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.androidx.core.ktx)
    api(libs.androidx.appcompat)
    api(libs.androidx.lifecycle.viewmodelKtx)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    add("ksp", libs.room.compiler)

    api(libs.coil.kt)
    api(libs.recyclerview)
    api(libs.mmkv)

    api(libs.crashreport)
    api(libs.juniversalchardet)
    api(libs.mupdf.fitz)
    api(libs.sardine) {
        exclude("stax")
        exclude("stax-api")
        exclude("xpp3")
    }

    api(libs.penfeizhou.awebp)
    api(libs.android.gif.drawable)

    api("org.jsoup:jsoup:1.22.1")

    api(project(":pdf-recyclerview"))

    //docx to html
    api(libs.mammoth)
    //html to epub
    api("io.documentnode:epub4j-core:4.2.2") {
        exclude("xmlpull")
    }

    api(libs.tiff.loader)
    api(libs.djvu.loader)
    api(libs.mobi.loader)
}