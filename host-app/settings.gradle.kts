// Google's Maven is reached through the Aliyun mirror: dl.google.com is blocked here without a proxy.
pluginManagement { repositories { maven("https://maven.aliyun.com/repository/google"); google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { maven("https://maven.aliyun.com/repository/google"); google(); mavenCentral() } }
rootProject.name = "dual-audio-host"
include(":app")
