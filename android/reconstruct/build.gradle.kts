plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}
group = "com.revellc.reconstruct"
version = "1.0.0"
android {
    namespace = "com.revellc.reconstruct"
    compileSdk = 36
    ndkVersion = "27.0.12077973"
    defaultConfig { minSdk = 26 }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation("com.google.ar:core:1.51.0")
    testImplementation("junit:junit:4.13.2")
}
