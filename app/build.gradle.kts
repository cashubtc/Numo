import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.parcelize")
    id("jacoco")
}

android {
    namespace = "com.electricdreams.numo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.electricdreams.numo"
        minSdk = 24
        targetSdk = 36
        versionCode = providers.gradleProperty("numoVersionCode").orElse("25").get().toInt()
        versionName = providers.gradleProperty("numoVersionName").orElse("1.9").get()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            enableUnitTestCoverage = true
            enableAndroidTestCoverage = true
        }
        create("play") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
        }
        // For testing Tap to Pay with real cards: Stripe only uses the phone's NFC reader in
        // an app that is not debuggable. Signed with the debug key and installed next to Numo
        // as "Numo Live", so it never replaces another build on a test phone.
        create("liveCards") {
            initWith(getByName("release"))
            isDebuggable = false
            applicationIdSuffix = ".livecards"
            versionNameSuffix = "-livecards"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    // Keep existing debug/release commands for direct APK distribution. The Play build
    // contains neither the APK installer permission nor the direct updater implementation.
    sourceSets {
        getByName("debug") {
            kotlin.srcDir("src/direct/java")
        }
        getByName("release") {
            kotlin.srcDir("src/direct/java")
            manifest.srcFile("src/direct/AndroidManifest.xml")
        }
        // Like the Play build: no APK installer or direct updater.
        getByName("liveCards").kotlin.srcDir("src/play/java")
        getByName("testDebug").kotlin.srcDir("src/testDirect/java")
        getByName("testRelease").kotlin.srcDir("src/testDirect/java")
        getByName("testDebug").resources.srcDir("src/testDirect/resources")
        getByName("testRelease").resources.srcDir("src/testDirect/resources")
    }
    
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }
    
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    
    kotlin {
        jvmToolchain(25)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        // We are not using Jetpack Compose in production UI; keep it disabled to
        // avoid version coupling between Compose compiler and Kotlin.
        compose = false
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        lintConfig = file("src/main/res/xml/lint.xml")
        baseline = file("lint-baseline.xml")
        abortOnError = false  // We want to build even with lint warnings
        // Also disable the specific NewApi checks for Optional
        disable += "NewApi"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            // Opt in to the onboarding preview PNGs: ./gradlew testDebugUnitTest -Dnumo.previews=true
            all { it.systemProperty("numo.previews", System.getProperty("numo.previews") ?: "false") }
        }
    }

    useLibrary("org.apache.http.legacy")
}

dependencies {
    val lifecycleVersion = "2.7.0"
    
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:$lifecycleVersion")

    // AndroidX Libraries
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.gridlayout:gridlayout:1.0.0")
    implementation("androidx.viewpager2:viewpager2:1.0.0")
    implementation("androidx.navigation:navigation-fragment-ktx:2.7.6")
    implementation("androidx.navigation:navigation-ui-ktx:2.7.6")
    // Used directly by BalanceRefreshBroadcast; previously only present transitively.
    implementation("androidx.localbroadcastmanager:localbroadcastmanager:1.1.0")
    
    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.20.0")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.2.1")
    testImplementation("androidx.test:core:1.5.0")
    testImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")

    // Project specific dependencies
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // implementation(files("libs/cashu-java-sdk-1.0-SNAPSHOT.jar"))

    // Jackson for JSON and CBOR processing
    implementation("com.fasterxml.jackson.core:jackson-databind:2.16.1")
    implementation("com.fasterxml.jackson.core:jackson-core:2.16.1")
    implementation("com.fasterxml.jackson.core:jackson-annotations:2.16.1")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-cbor:2.16.1")
    
    // CBOR library from Peter O. Upokecenter
    implementation("com.upokecenter:cbor:4.5.2")

    // Gson for JSON serialization
    implementation("com.google.code.gson:gson:2.10.1")

    // QR code generation (ZXing core)
    implementation("com.google.zxing:core:3.5.3")

    // CDK Kotlin bindings
    implementation("org.cashudevkit:cdk-android:0.18.8")
    
    // ML Kit Barcode Scanning
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    
    // CameraX for barcode scanning UI
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    
    // ExifInterface for camera image rotation correction
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    
    // Flexbox layout for tag-based category selection
    implementation("com.google.android.flexbox:flexbox:3.0.0")
    
    // Custom Tabs for embedded web links
    implementation("androidx.browser:browser:1.8.0")

    // Stripe Terminal: Tap to Pay card acceptance on the merchant's phone (Android 13+).
    implementation("com.stripe:stripeterminal-core:6.0.0")
    implementation("com.stripe:stripeterminal-taptopay:6.0.0")
    "playImplementation"("com.google.android.play:app-update-ktx:2.1.0")
    "liveCardsImplementation"("com.google.android.play:app-update-ktx:2.1.0")
}

tasks.withType<Test>().configureEach {
    // Allow room for Robolectric's image decoding across the full suite.
    maxHeapSize = "1g"

    javaLauncher = javaToolchains.launcherFor {
        languageVersion = JavaLanguageVersion.of(25)
    }

    configure<org.gradle.testing.jacoco.plugins.JacocoTaskExtension> {
        isIncludeNoLocationClasses = true
        excludes = listOf("jdk.internal.*")
    }
}

tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")

    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(true)
    }

    // Use layout.buildDirectory instead of project.buildDir (deprecated)
    val buildDir = layout.buildDirectory.get().asFile
    
    val debugTree = files(
        "$buildDir/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes",
        "$buildDir/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
    ).asFileTree.matching {
        exclude(
            "**/R.class",
            "**/R$*.class",
            "**/BuildConfig.*",
            "**/Manifest*.*",
            "**/*Test*.*",
            "android/**/*.*"
        )
    }
    val mainSrc = "${project.projectDir}/src/main/java"

    sourceDirectories.setFrom(files(mainSrc, "${project.projectDir}/src/direct/java"))
    classDirectories.setFrom(files(debugTree))
    executionData.setFrom(fileTree(buildDir) {
        include(
            "outputs/unit_test_code_coverage/debugUnitTest/testDebugUnitTest.exec",
            "jacoco/testDebugUnitTest.exec"
        )
    })
}
