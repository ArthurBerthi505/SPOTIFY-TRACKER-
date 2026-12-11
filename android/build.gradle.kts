plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}

// Ajuste só desta máquina (vem do local.properties, que não vai para o controle de versão):
// onde ficam os arquivos gerados pelo build. Existe porque algumas ferramentas do Android
// ainda falham com caminhos muito longos no Windows.
val localProps = java.util.Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
localProps.getProperty("build.dir")?.let { dir ->
    allprojects { layout.buildDirectory.set(file("$dir/${project.name}")) }
}
