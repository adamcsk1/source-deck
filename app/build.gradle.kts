import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    jacoco
}

val versionCodeTimestamp = ZonedDateTime.now(ZoneOffset.UTC)
    .format(DateTimeFormatter.ofPattern("yyMMddHH", Locale.ROOT)).toInt()
val appVersionName = providers.gradleProperty("appVersionName")
    .orElse(providers.environmentVariable("VERSION_NAME"))
    .orElse("1.0.0")

val releaseKeystorePath = providers.environmentVariable("ANDROID_KEYSTORE_PATH")
val releaseKeystorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD")
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS")
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD")

base {
    archivesName.set("source-deck")
}

android {
    namespace = "com.adamcsk1.sourcedeck"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.adamcsk1.sourcedeck"
        minSdk = 25
        targetSdk = 36
        versionCode = versionCodeTimestamp
        versionName = appVersionName.get()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    buildTypes {
        debug {
            enableUnitTestCoverage = true
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (releaseKeystorePath.isPresent) {
                signingConfig = signingConfigs.create("release") {
                    storeFile = file(releaseKeystorePath.get())
                    storePassword = releaseKeystorePassword.get()
                    keyAlias = releaseKeyAlias.get()
                    keyPassword = releaseKeyPassword.get()
                }
            }
        }
    }
}

jacoco {
    toolVersion = "0.8.16"
}

// JVM tests cover the controller, protocol, transport and encryption. Keystore and UI run on Android.
val testedClasses = fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")) {
    include("**/sourcedeck/control/**", "**/sourcedeck/network/**", "**/sourcedeck/data/ProfileCipher*.class")
}
val testExecution = layout.buildDirectory.file("outputs/unit_test_code_coverage/debugUnitTest/testDebugUnitTest.exec")

// JaCoCo otherwise skips verification when an AGP upgrade moves its output.
val checkCoverageInputs = tasks.register("checkCoverageInputs") {
    dependsOn("testDebugUnitTest")
    doLast {
        check(!testedClasses.isEmpty) { "No SourceDeck classes found for coverage" }
        check(testExecution.get().asFile.length() > 0) { "Missing unit test execution data" }
    }
}

val unitCoverage = tasks.register<JacocoReport>("unitCoverage") {
    group = "verification"
    dependsOn(checkCoverageInputs)
    classDirectories.setFrom(testedClasses)
    sourceDirectories.setFrom("src/main/kotlin")
    executionData.setFrom(testExecution)
    reports {
        html.required.set(true)
        xml.required.set(true)
    }
}

val verifyUnitCoverage = tasks.register<JacocoCoverageVerification>("verifyUnitCoverage") {
    group = "verification"
    dependsOn(unitCoverage)
    classDirectories.setFrom(testedClasses)
    executionData.setFrom(testExecution)
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.95".toBigDecimal()
            }
        }
    }
}

tasks.named("check") { dependsOn(verifyUnitCoverage) }

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel:2.11.0")
    implementation("androidx.tv:tv-material:1.1.0")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
