plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.stormvr.app"
    compileSdk = 34

    defaultConfig {
        // ID PRÓPRIO: instala ao lado do StormVR oficial (com.stormvr.app) em vez de conflitar com ele
        applicationId = "com.stormvr.app.mod"
        minSdk = 26
        targetSdk = 34
        // no GitHub Actions cada build ganha um número maior (o celular aceita como atualização); local = 1
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "0").toInt()
        versionCode = 600 + run
        versionName = "0.6-mod" + (if (run > 0) ".$run" else "")
        // só processadores de celular ARM: tira as bibliotecas x86 (emulador/PC) do OpenCV/LiteRT/MediaPipe e encolhe muito o APK
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    // Assinatura própria (segredos KEYSTORE_BASE64 / KEYSTORE_PASSWORD no GitHub). Sem ela, usa a chave de teste do PC.
    val ksFile = System.getenv("KEYSTORE_FILE")?.let { file(it) }
    signingConfigs {
        if (ksFile != null && ksFile.exists()) create("mod") {
            storeFile = ksFile
            storeType = "PKCS12"
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "stormvrmod"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("mod") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { aidl = true }                                   // IShellService (UserService do Shizuku)
    packaging { resources { pickFirsts.add("META-INF/versions/9/OSGI-INF/MANIFEST.MF") } }   // bouncycastle duplicado (Moonlight)
    androidResources { noCompress.add("task") }                     // o MediaPipe lê o modelo direto do APK
}

// Modelo de mãos DENTRO do APK: o app não depende mais de baixar ~8 MB na primeira vez (issue #12, versão sem ARCore etc.).
// Baixado uma vez na compilação; se estiver sem internet, o build segue e o app usa o download em tempo de execução.
val handModel = file("src/main/assets/hand_landmarker.task")
val downloadHandModel by tasks.registering {
    description = "Baixa o hand_landmarker.task do MediaPipe para app/src/main/assets"
    outputs.file(handModel)
    onlyIf { !handModel.exists() || handModel.length() < 1_000_000L }
    doLast {
        val url = "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"
        val tmp = layout.buildDirectory.file("tmp/hand_landmarker.task.part").get().asFile
        try {
            tmp.parentFile.mkdirs()
            uri(url).toURL().openStream().use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
            if (tmp.length() < 1_000_000L) throw GradleException("arquivo incompleto")
            handModel.parentFile.mkdirs()
            tmp.copyTo(handModel, overwrite = true)
            logger.lifecycle("StormVR: modelo de mãos embutido (${handModel.length() / 1024} KB)")
        } catch (e: Exception) {
            logger.warn("StormVR: não consegui baixar o modelo de mãos (${e.message}); o app vai baixar na primeira vez.")
        } finally {
            tmp.delete()
        }
    }
}
tasks.named("preBuild") { dependsOn(downloadHandModel) }
dependencies {
    // S Pen Remote SDK da Samsung (opcional): coloque spenremote-v1.0.X.jar e sdk-v1.0.0.jar em app/libs. Sem eles o app compila igual (a S Pen so fica desligada).
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar"))))
    // Vindas do app VR Room (agora dentro do StormVR): so a Sala VR usa estas duas.
    implementation("com.google.ar:core:1.44.0")                    // 6DoF (rastreamento de posicao por camera)
    implementation("com.google.mediapipe:tasks-vision:0.10.14")    // rastreamento de maos
    implementation(project(":moonlightcore"))                      // streaming Moonlight (nucleo do Artemis)
    // Shizuku (operacoes privilegiadas sem root no Android 11+): API oficial https://github.com/RikkaApps/Shizuku-API
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")             // ShizukuProvider: recebe o Binder do servico Shizuku ao abrir o app
}
