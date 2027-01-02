plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// El motor y los modelos NO se duplican en la app: se copian de la raíz del repositorio al compilar.
val raiz = rootDir.parentFile
val motorDir = layout.buildDirectory.dir("motor/kotlin")
val modelosDir = layout.buildDirectory.dir("motor/assets")

val copiarMotor by tasks.registering(Sync::class) {
    from(raiz) { include("ExplodingKittens.kt", "Players.kt", "Main.kt", "Bridge.kt", "Mlp.kt") }
    into(motorDir)
}
val copiarModelos by tasks.registering(Sync::class) {
    from(raiz.resolve("modelos")) { include("ppo_kittens.bin", "dqn_kittens.bin", "dqn_v2.bin") }
    into(modelosDir)
}

android {
    namespace = "com.mechacorta.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mechacorta.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    sourceSets["main"].java.srcDir(motorDir)
    sourceSets["main"].assets.srcDir(modelosDir)

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.testLogging { events("passed", "failed"); showStandardStreams = true }
            it.maxHeapSize = "2g"
        }
    }
}

tasks.named("preBuild") { dependsOn(copiarMotor, copiarModelos) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
