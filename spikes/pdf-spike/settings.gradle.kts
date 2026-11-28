// SPIKE (v1.3 PDF engine, docs/decisions/0002-pdf-engine.md): throwaway, not part of the app build.
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "spike-pdf"
include(":app")
