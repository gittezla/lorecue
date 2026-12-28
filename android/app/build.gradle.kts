plugins {
    id("com.android.application")
}

/** A signing value from a Gradle property ("lorecue.keystore") or the environment ("LORECUE_KEYSTORE"). */
fun signing(property: String, variable: String): String? =
    providers.gradleProperty("lorecue.$property").orElse(providers.environmentVariable(variable)).orNull?.takeIf { it.isNotBlank() }

val keystorePath = signing("keystore", "LORECUE_KEYSTORE")

android {
    namespace = "io.github.gittezla.lorecue"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.gittezla.lorecue"
        minSdk = 28
        targetSdk = 37
        versionCode = 12
        versionName = "0.7.5"
    }

    signingConfigs {
        if (keystorePath != null) create("release") {
            storeFile = file(keystorePath)
            storePassword = signing("keystorePassword", "LORECUE_KEYSTORE_PASSWORD")
            keyAlias = signing("keyAlias", "LORECUE_KEY_ALIAS")
            keyPassword = signing("keyPassword", "LORECUE_KEY_PASSWORD")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            // Without a keystore this stays null and the APK is built unsigned
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Temporary files go to the build folder. /tmp often lives in memory, and the download tests need free space
            val temp = layout.buildDirectory.dir("tmp/tests").get().asFile
            it.systemProperty("java.io.tmpdir", temp.path)
            it.doFirst {
                temp.deleteRecursively()
                temp.mkdirs()
            }
            // Robolectric needs access to JDK internals
            it.jvmArgs(
                "-Xmx1536m",
                "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
            )
        }
    }

    lint {
        abortOnError = true
        error += "NewApi"
        // All views are made in code, never in a layout editor
        disable += "ViewConstructor"
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    val media3 = "1.11.1"
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-session:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")

    testImplementation("junit:junit:4.13.2")
    // The real org.json classes for plain JVM tests; the Android jar only holds stubs
    testImplementation("org.json:json:20260814")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.5.1")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test:core:1.7.0")
}
