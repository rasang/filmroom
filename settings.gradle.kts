pluginManagement {
    repositories {
        google { content { includeGroupByRegex("com\\.android.*"); includeGroupByRegex("androidx.*"); includeGroupByRegex("com\\.google\\.testing.*") } }
        mavenCentral {
            providers.environmentVariable("FILMROOM_MAVEN_CENTRAL_URL").orNull?.let { url = uri(it) }
        }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google { content { includeGroupByRegex("com\\.android.*"); includeGroupByRegex("androidx.*"); includeGroupByRegex("com\\.google\\.testing.*") } }
        mavenCentral {
            providers.environmentVariable("FILMROOM_MAVEN_CENTRAL_URL").orNull?.let { url = uri(it) }
        }
    }
}
rootProject.name="Filmroom"
include(":app")
