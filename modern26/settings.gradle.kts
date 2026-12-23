pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/") {
            name = "Fabric"
            content { includeGroupAndSubgroups("net.fabricmc") }
        }
        gradlePluginPortal()
        mavenCentral()
        maven("https://maven.neoforged.net/releases/") { name = "NeoForge" }
    }
}

rootProject.name = "DangoMusic-26"

// 共用代码（core + ui）在 ../common，作为组合构建引进来
includeBuild("../common")

// 26.x 起 Minecraft 不再混淆：Fabric 用新的 fabric-loom，NeoForge 用 ModDevGradle，
// 这两个和 modern/ 用的 Architectury Loom 不能放在同一个构建里，所以单独一个文件夹。
// 代码照样用 modern/src 里的（共用部分 + src/mc<版本>/）。
val targets = listOf(
    "26.1.2-fabric", "26.1.2-neoforge", "26.2-fabric", "26.2-neoforge",
    "26.3-fabric", "26.3-neoforge", "26.4-fabric", "26.4-neoforge", "26.4.1-fabric", "26.4.1-neoforge",
)
// 单独构建一个版本时，避免下载和配置其他版本的游戏及依赖。
val target = providers.gradleProperty("target").orNull
require(target == null || target in targets) { "Unknown target: $target" }
targets.filter { target == null || it == target }.forEach {
    include(it)
    project(":$it").projectDir = file("versions/$it")
}
