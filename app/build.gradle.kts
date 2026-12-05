import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * Google Places / Geocoding key, baked into BuildConfig.GOOGLE_MAPS_API_KEY.
 *
 * Lookup order:
 *  1. environment variables (GOOGLE_MAPS_API_KEY is the one already set on this machine)
 *  2. Gradle property: -PgoogleMapsApiKey=... or googleMapsApiKey=... in gradle.properties
 *  3. local.properties (never committed): GOOGLE_MAPS_API_KEY=...
 *
 * The key is only used for HTTPS search calls from MainActivity; map tiles stay on Esri/OSM.
 */
fun resolveGoogleMapsApiKey(): String {
    val envNames = listOf(
        "GOOGLE_MAPS_API_KEY",
        "GOOGLE_MAP_API_KEY",
        "GOOGLE_PLACES_API_KEY",
        "MAPS_API_KEY",
        "GOOGLE_API_KEY",
        "GMAPS_API_KEY"
    )
    envNames.firstNotNullOfOrNull { name ->
        System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }
    }?.let { return it }

    (project.findProperty("googleMapsApiKey") as? String)
        ?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        val props = Properties()
        localPropertiesFile.inputStream().use { props.load(it) }
        listOf("GOOGLE_MAPS_API_KEY", "googleMapsApiKey", "google.maps.api.key")
            .firstNotNullOfOrNull { name ->
                props.getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
            }?.let { return it }
    }
    return ""
}

val googleMapsApiKey: String = resolveGoogleMapsApiKey()

if (googleMapsApiKey.isNotBlank()) {
    logger.lifecycle("Google search key loaded (length ${googleMapsApiKey.length}).")
} else {
    logger.lifecycle(
        "Google search key NOT found. Set GOOGLE_MAPS_API_KEY (repo secret in GitHub Actions, " +
            "environment variable, or googleMapsApiKey in local.properties) and rebuild."
    )
}

android {
    namespace = "com.example.gpsmapcamera"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.gpsmapcamera"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"

        // Google location search (optional). Empty string = Google tab explains that it needs a key.
        val escapedKey = googleMapsApiKey.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "GOOGLE_MAPS_API_KEY", "\"$escapedKey\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("com.google.openlocationcode:openlocationcode:1.0.4")
}
