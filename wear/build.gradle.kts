plugins {
    id("com.android.application")
}

android {
    namespace = "dev.mishakov.pockethub.wear"
    compileSdk = 37

    defaultConfig {
        // Match the existing phone debug application ID. No production variant yet.
        applicationId = "dev.mishakov.pockethub.release.dev"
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
            // Assemble only. Do not generate or reuse signing keys for the scaffold.
            signingConfig = null
        }
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { it.enable = false }
}

dependencies {
    implementation("com.google.zxing:core:3.5.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
