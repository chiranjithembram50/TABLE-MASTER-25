import java.net.URI
import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun configValue(key: String): String {
    val envVal = System.getenv(key)?.trim().orEmpty()
    if (envVal.isNotEmpty()) return envVal
    return localProps.getProperty(key, "").trim()
}

// ---------------------------------------------------------------------------------------------
// Supabase build-time configuration — resolved ONCE here and used by both BuildConfig and the
// guard at the bottom of this file. Values come from the GitHub Actions secrets
// SUPABASE_URL / SUPABASE_ANON_KEY (env) or from local.properties for local builds.
//
// ROOT CAUSE FIXED HERE: the app appends "/auth/v1/..." and "/rest/v1/..." to the configured
// URL, so the secret MUST be the project root (https://<ref>.supabase.co). A URL that already
// contained an API path (e.g. ".../rest/v1") produced requests like "/rest/v1/auth/v1/token",
// which Supabase answers with "Invalid path specified in request URL". We normalise to the
// project root and warn loudly so the secret can be corrected.
// ---------------------------------------------------------------------------------------------
val supabaseUrlRaw = configValue("SUPABASE_URL")
val supabaseAnonKey = configValue("SUPABASE_ANON_KEY")

fun projectRoot(raw: String): String {
    if (raw.isBlank()) return ""
    return runCatching {
        val uri = URI(raw)
        val root = "${uri.scheme}://${uri.rawAuthority}"
        if (!uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") {
            logger.warn("WARNING: SUPABASE_URL contained a path ('${uri.rawPath}'); using the project root '$root' instead. Please fix the secret to the plain project URL.")
        }
        if (!uri.rawQueryQuery.isNullOrEmpty()) {
            logger.warn("WARNING: SUPABASE_URL contained a query string; ignored.")
        }
        root
    }.getOrElse { raw.trimEnd('/') }
}

val supabaseUrl = projectRoot(supabaseUrlRaw)

android {
    namespace = "com.tablemaster25.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tablemaster25.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        buildConfigField("String", "SUPABASE_URL", "\"${supabaseUrl.replace("\"", "\\\"")}\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${supabaseAnonKey.replace("\"", "\\\"")}\"")
    }

    signingConfigs {
        create("release") {
            val keystorePath = configValue("KEYSTORE_PATH")
            if (keystorePath.isNotEmpty() && file(keystorePath).exists()) {
                storeFile = file(keystorePath)
                storePassword = configValue("KEYSTORE_PASSWORD")
                keyAlias = configValue("KEY_ALIAS")
                keyPassword = configValue("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val relConfig = signingConfigs.findByName("release")
            if (relConfig?.storeFile != null) {
                signingConfig = relConfig
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // android.util.Log etc. return defaults in JVM unit tests instead of throwing "not mocked".
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Supabase build-time configuration guard
//
// SUPABASE_URL / SUPABASE_ANON_KEY come from GitHub Actions secrets (see
// .github/workflows/android-build.yml) or from local.properties for local builds.
//  * Release artifacts are BLOCKED when the configuration is missing or invalid.
//  * A secret / service_role key is refused in every case: only the public anon /
//    publishable key may be embedded in the APK.
//  * Debug builds only warn, so unit tests and local development keep working.
// ---------------------------------------------------------------------------------------------
val supabaseUrlForCheck = supabaseUrl
val supabaseAnonKeyForCheck = supabaseAnonKey

fun jwtPayload(jwt: String): String? = runCatching {
    val segment = jwt.split(".").getOrNull(1) ?: return@runCatching null
    String(Base64.getUrlDecoder().decode(segment), Charsets.UTF_8)
}.getOrNull()

val supabaseConfigProblems = buildList {
    if (supabaseUrlForCheck.isBlank()) {
        add("SUPABASE_URL is not set — add the GitHub Actions secret (or local.properties entry) and rebuild.")
    } else if (!supabaseUrlForCheck.startsWith("http")) {
        add("SUPABASE_URL must start with https:// (got '${supabaseUrlForCheck.take(32)}…').")
    }
    if (supabaseAnonKeyForCheck.isBlank()) {
        add("SUPABASE_ANON_KEY is not set — add the GitHub Actions secret (or local.properties entry) and rebuild.")
    }
}

// A privileged key is a hard failure for EVERY variant — it must never reach an APK.
val privilegedKeyProblem = run {
    val jwtRole = jwtPayload(supabaseAnonKeyForCheck)
        ?.let { Regex("\"role\"\\s*:\\s*\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
    when {
        supabaseAnonKeyForCheck.startsWith("sb_secret_") ->
            "SUPABASE_ANON_KEY looks like a Supabase SECRET key — never embed it in the app; use the anon / publishable key."
        jwtRole != null && jwtRole != "anon" ->
            "SUPABASE_ANON_KEY carries JWT role '$jwtRole' — only the 'anon' public key may be embedded in the APK."
        else -> null
    }
}
if (privilegedKeyProblem != null) {
    throw GradleException("TABLE MASTER 25 backend configuration is invalid:\n - $privilegedKeyProblem")
}

if (supabaseConfigProblems.isNotEmpty()) {
    val supabaseConfigMessage = "TABLE MASTER 25 backend configuration is missing:\n - " +
        supabaseConfigProblems.joinToString("\n - ")
    logger.warn("WARNING: $supabaseConfigMessage\nDebug builds will start without a backend; release builds are blocked.")
    tasks.matching { it.name == "assembleRelease" || it.name == "bundleRelease" }.configureEach {
        doFirst { throw GradleException(supabaseConfigMessage) }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // Core & AppCompat (locale switching)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    // Jetpack Compose + Material 3
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material3:material3-window-size-class")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // Coroutines & Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Offline Database (Room + KSP)
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Background Reminders & Sync (WorkManager)
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // Supabase HTTP + Realtime WebSocket Client (OkHttp)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Debug & Testing
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
