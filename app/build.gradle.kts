plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "il.botdeck.app"
    compileSdk = 34
    testOptions { unitTests.isIncludeAndroidResources = true }
    defaultConfig {
        applicationId = "il.botdeck.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "1.0.2"
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
}

tasks.withType<Test>().configureEach {
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    addTestOutputListener { descriptor, event ->
        if (descriptor.name.startsWith("renderSyntheticConversation") && event.message.startsWith("BOTDECK_RENDER_"))
            logger.lifecycle(event.message.trim())
    }
    afterSuite(KotlinClosure2<org.gradle.api.tasks.testing.TestDescriptor, org.gradle.api.tasks.testing.TestResult, Unit>({ suite, result ->
        if (suite.parent == null) logger.lifecycle("BotDeck tests: ${result.testCount}, failed: ${result.failedTestCount}")
    }))
}
