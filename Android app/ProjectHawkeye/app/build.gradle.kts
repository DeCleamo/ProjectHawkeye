import org.gradle.process.CommandLineArgumentProvider

plugins {
    alias(libs.plugins.android.application)
}

val robolectricSdk by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

abstract class RobolectricSdkArguments : CommandLineArgumentProvider {
    @get:Classpath
    abstract val sdk: ConfigurableFileCollection

    override fun asArguments() =
        listOf("-Drobolectric.dependency.dir=${sdk.singleFile.parentFile.absolutePath}")
}

android {
    namespace = "com.example.projecthawkeye"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.projecthawkeye"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions.unitTests.all {
        // Resolve the host test runtime via Gradle to keep artifacts in its local cache.
        it.jvmArgumentProviders.add(objects.newInstance(RobolectricSdkArguments::class.java).apply {
            sdk.from(robolectricSdk)
        })
        it.systemProperty("java.io.tmpdir", it.temporaryDir)
    }
}

dependencies {
    implementation(libs.activity.ktx)
    implementation(libs.appcompat)
    implementation(libs.constraintlayout)
    implementation(libs.material)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    robolectricSdk(libs.robolectricAndroid)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.ext.junit)
}
