import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.tracker"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.spotifytracker"
        // Android 8: o piso de java.time e java.util.Base64, que o código usa. O SQL foi escrito para o SQLite 3.19 desse
        // Android (sem upsert, sem JSON1), então roda igual nos mais novos.
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Modelo de IA dentro do celular (llama.cpp): só arm64, que é o que os celulares de hoje usam. Sem x86 e sem
        // armeabi-v7a, o APK não cresce com bibliotecas que ninguém vai carregar.
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                // O C++ do modelo precisa de otimização mesmo no build de debug: sem ela a geração leva horas.
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_static")
            }
        }
    }

    ndkVersion = "28.2.13676358"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
            // Caminhos curtos no build nativo (o Windows tropeça perto de 260 caracteres); segue o build.dir do local.properties.
            val buildDirProp = Properties().also { p ->
                rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { p.load(it) }
            }.getProperty("build.dir")
            if (buildDirProp != null) buildStagingDirectory = file("$buildDirProp/cxx")
        }
    }

    buildTypes {
        debug {
            // Outro pacote (app.spotifytracker.debug): os testes no aparelho instalam e desinstalam só este,
            // e nunca tocam no app de verdade nem nos dados dele.
            applicationIdSuffix = ".debug"
        }
        release {
            // Sem minificação: o APK fica maior, mas não há risco de o R8 remover algo que a reflexão
            // (serialização, WebView) precisa. Assinado com a chave de debug, o que basta para instalar direto no aparelho.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-opt-in=kotlinx.serialization.ExperimentalSerializationApi")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}", "/META-INF/INDEX.LIST", "/META-INF/io.netty.versions.properties",
            "/META-INF/DEPENDENCIES", "/META-INF/LICENSE*", "/META-INF/NOTICE*",
        )
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    // SDK oficial do Claude (o de Java; Kotlin usa o mesmo). A chave vem das Configurações do app, nunca do código.
    implementation("com.anthropic:anthropic-java:3.16.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
