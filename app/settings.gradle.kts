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
// Один модуль: приложение ТСД Signa. Сканер (uz.signa.tsd.scan) и фильтр кодов (uz.signa.tsd.codes) — чистые
// пакеты без зависимостей от приложения, со своими JVM-тестами.
rootProject.name = "signa-tsd"
