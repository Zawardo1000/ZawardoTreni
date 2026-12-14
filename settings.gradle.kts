pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "ZawardoTreni"
include(":app")
include(":data")

/*
 * Versioni minime (dal 14/12/2026): librerie che non chiediamo noi ma che arrivano con altre o con gli strumenti
 * (plugin Android, lint, KSP) e che nelle versioni chieste avevano falle note su OSV. Vale per i plugin
 * e per tutti i moduli: una versione più bassa si alza a questa, una più alta resta (guava tiene il suo -android, se
 * lo chiede così). Stesso blocco di timbro (C:\Workspace\timbro\android), dove il controllo notturno del server
 * dice quando serve aggiungerne o alzarne una; una voce si toglie quando nessuno chiede più una versione più bassa.
 */
val versioniMinime = mapOf(
    "com.google.guava:guava" to "33.8.0-jre",       // CVE-2026-102554 (plugin Android, lint, KSP)
    "org.bouncycastle:*-jdk18on" to "1.87",         // plugin Android e lint: una critica nella 1.80.2
    "org.apache.commons:commons-lang3" to "3.22.0", // plugin Android e lint
    "org.apache.httpcomponents:httpclient" to "4.5.14", // lint
    "org.bitbucket.b_c:jose4j" to "0.9.7",          // plugin Android
    "org.jdom:jdom2" to "2.0.6.1",                  // plugin Android
)

fun numeri(v: String) = v.substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }

fun piuBassa(a: String, b: String): Boolean {
    val x = numeri(a)
    val y = numeri(b)
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = x.getOrElse(i) { 0 }
        val q = y.getOrElse(i) { 0 }
        if (p != q) return p < q
    }
    return false
}

/** La versione minima per questo modulo, se quella chiesta è più bassa; altrimenti null. */
fun minimaPer(gruppo: String, modulo: String, chiesta: String?): String? {
    if (chiesta.isNullOrEmpty() || !chiesta[0].isDigit()) return null  // senza versione o con un intervallo
    val nome = "$gruppo:$modulo"
    val minima = versioniMinime.entries.firstOrNull { (m, _) ->
        Regex(m.split("*").joinToString(".*") { Regex.escape(it) }).matches(nome)
    }?.value ?: return null
    if (!piuBassa(chiesta, minima)) return null
    val suffisso = chiesta.substringAfter('-', "")  // -android resta -android
    return if (suffisso.isEmpty() || '-' !in minima) minima else minima.substringBefore('-') + "-" + suffisso
}

val alzaRichieste = Action<DependencyResolveDetails> {
    minimaPer(requested.group, requested.name, requested.version)?.let {
        useVersion(it)
        because("versione minima senza falle note (settings.gradle.kts)")
    }
}

gradle.allprojects {
    buildscript.configurations.configureEach { resolutionStrategy.eachDependency(alzaRichieste) }
    configurations.configureEach { resolutionStrategy.eachDependency(alzaRichieste) }
}
