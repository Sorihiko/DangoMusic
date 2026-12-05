package me.sorihiko.dango

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale

/**
 * 登录凭证放在用户目录里，不放 .minecraft/config：
 * 整合包导出时通常把 config 整个带上，登录信息放在那里会跟着整合包一起发出去。
 *
 *   Windows  %APPDATA%\DangoMusic
 *   macOS    ~/Library/Application Support/DangoMusic
 *   其他     $XDG_DATA_HOME/dangomusic（默认 ~/.local/share/dangomusic）
 *
 * 所以同一台电脑上的所有整合包共用一份登录。用户目录用不了时退回 config 目录。
 */
object CredentialStore {

    /** 以前存在 config 目录里的凭证文件，启动时搬走 */
    private val FILES = listOf(
        "netease_cookie.txt",
        "qq_session.json",
        "kugou_session.json",
        "kugou_device.json",
        "firebase_auth.json",
    )

    /** 这台电脑上放凭证的目录；算不出来（路径不合法等）返回 null */
    fun userDir(): Path? = try {
        val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val home = Paths.get(System.getProperty("user.home"))
        fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }?.takeIf { it.isAbsolute }
        when {
            os.contains("win") -> (env("APPDATA") ?: home.resolve("AppData").resolve("Roaming")).resolve("DangoMusic")
            os.contains("mac") || os.contains("darwin") ->
                home.resolve("Library").resolve("Application Support").resolve("DangoMusic")
            else -> (env("XDG_DATA_HOME") ?: home.resolve(".local").resolve("share")).resolve("dangomusic")
        }
    } catch (_: Exception) {
        null
    }

    /**
     * 准备好 [target] 并把 [legacy]（config 目录）里的旧凭证搬过去，返回之后实际用的目录。
     * [target] 建不了或写不了时返回 [legacy]，旧文件原样留着。
     */
    fun open(target: Path, legacy: Path): Path {
        try {
            prepare(target)
        } catch (e: Exception) {
            DangoLogger.warn("Credential folder unavailable ({}); logins stay in the config folder", e.javaClass.simpleName)
            return legacy
        }
        if (target.toAbsolutePath().normalize() == legacy.toAbsolutePath().normalize()) return target
        for (name in FILES) migrate(name, legacy, target)
        return target
    }

    private fun prepare(dir: Path) {
        val created = !Files.isDirectory(dir)
        Files.createDirectories(dir)
        if (created) {
            // 只让自己能读（Windows 的用户目录本来就是，这里不支持也没关系）
            try {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
            } catch (_: Exception) {
            }
        }
        Files.delete(Files.createTempFile(dir, "write", ".tmp"))
    }

    /**
     * 新目录里还没有这份凭证就搬过去；已经有了就只删掉 config 里的那份
     * （新目录里的是这台电脑上登录的，config 里的可能是跟着整合包来的）。
     */
    private fun migrate(name: String, legacy: Path, target: Path) {
        try {
            Files.deleteIfExists(legacy.resolve("$name.tmp"))
            val old = legacy.resolve(name)
            if (!Files.isRegularFile(old)) return
            val new = target.resolve(name)
            val missing = !Files.exists(new) || (Files.isRegularFile(new) && Files.size(new) == 0L)
            if (missing && Files.size(old) > 0L) Files.move(old, new, StandardCopyOption.REPLACE_EXISTING)
            else Files.delete(old)
        } catch (e: Exception) {
            DangoLogger.warn("Could not move {} out of the config folder: {}", name, e.javaClass.simpleName)
        }
    }
}
