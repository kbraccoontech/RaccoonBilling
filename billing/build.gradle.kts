plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
}

android {
    namespace = "io.github.kbraccoontech.raccoonbilling"
    compileSdk = 37

    defaultConfig {
        minSdk = 23
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Publish the release variant with its sources (JitPack / GitHub Packages / Maven local).
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

afterEvaluate {
    publishing {
        publications {
            register<MavenPublication>("release") {
                from(components["release"])
                groupId = "io.github.kbraccoontech" // JitPack replaces it with com.github.<user>.<repo>
                artifactId = "RaccoonBilling"
                version = "0.2.0"
            }
        }
    }
}

dependencies {
    // The Play Billing types never appear in this module's public API: it is an implementation detail,
    // used only inside the gateway.play package. Host apps never import com.android.billingclient.
    implementation(libs.play.billing.ktx)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.datastore.preferences)
    // StateFlow / SharedFlow appear in the public API.
    api(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
