plugins {
    id("com.android.application")
}

android {
    namespace = "dev.mishakov.pockethub.wear"
    compileSdk = 37
    buildFeatures { buildConfig = true }

    defaultConfig {
        // Wear Data Layer authenticates the installed application ID and certificate.
        applicationId = "dev.mishakov.pockethub.release"
        versionCode = 13
        versionName = "0.1.0-beta.13"
        minSdk = 30
        targetSdk = 36
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            signingConfig = null
        }
        getByName("release") {
            // Any trusted signing step is external and receives only the verified APK.
            isDebuggable = false
            signingConfig = null
        }
    }
}

// Run the same regression suite on the actual release variant, not only the debug app ID.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests.getValue(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
}

// No exported profile installer receiver or startup provider in this standalone watch application.
configurations.configureEach {
    exclude(group = "androidx.profileinstaller", module = "profileinstaller")
}

dependencies {
    implementation("androidx.core:core:1.17.0")
    implementation("androidx.wear:wear:1.4.0")
    implementation("androidx.wear:wear-ongoing:1.1.1")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation("com.google.zxing:core:3.5.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
