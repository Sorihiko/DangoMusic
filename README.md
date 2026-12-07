<p align="center"><img src="docs/logo.png" alt="Dango Music" width="220"></p>

<h1 align="center">Dango Music</h1>

<p align="center"><em>A Minecraft mod that brings NetEase Cloud Music, QQ Music, Kugou and Spotify into the game: music player, 3D in-world lyrics, cockpit lyrics, song card HUD, Dynamic Island and Listen Together.</em></p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Sorihiko/DangoMusic?style=for-the-badge&label=license&labelColor=555555&color=FF5C8A" alt="License"></a>
  <a href="https://github.com/Sorihiko/DangoMusic/stargazers"><img src="https://img.shields.io/github/stars/Sorihiko/DangoMusic?style=for-the-badge&label=stars&labelColor=555555&color=FF5C8A" alt="Stars"></a>
  <a href="https://github.com/Sorihiko/DangoMusic/releases"><img src="https://img.shields.io/github/v/release/Sorihiko/DangoMusic?style=for-the-badge&label=dango&labelColor=555555&color=FF5C8A" alt="Version"></a>
</p>

在 Minecraft 里听网易云音乐 / QQ 音乐 / 酷狗 / Spotify 的 mod：播放器、漂浮在世界里的 3D 歌词、驾驶舱歌词、Song card、灵动岛，还能和朋友一起听歌。

<p align="center"><img src="docs/screenshots/lyrics-3d.jpg" alt="3D 歌词" width="100%"></p>

| | | |
|:---:|:---:|:---:|
| <img src="docs/screenshots/home.jpg" alt="首页"> | <img src="docs/screenshots/playlist.jpg" alt="歌单"> | <img src="docs/screenshots/coverflow.jpg" alt="封面墙"> |

## 功能

- **播放器**（默认按 `M`，主菜单也能打开）：首页、推荐、排行榜、歌单、搜索，列表 / 封面墙两种视图；右键歌曲可以下一首播放、加到歌单、查看专辑
- **四个音源**：网易云 / QQ 音乐 / 酷狗在游戏内扫码登录（会员歌曲需要对应平台的会员）；Spotify 在浏览器里登录，见下面的 [Spotify](#spotify)
- **歌词**：逐字歌词，3D 歌词漂浮在世界里，带发光、抖动、文闪等效果；驾驶舱歌词贴在屏幕一侧
- **Song card / 灵动岛**：屏幕上显示正在播放，打开聊天栏可以直接拖到别的位置
- **歌手页 / 专辑页**：点歌手名看热门歌曲、专辑和简介，点专辑名看整张专辑
- **一起听歌**：分享房间码，所有人同步到同一首歌、同一秒；局域网 / 内网穿透联机时直接经房主的游戏同步，不用 Firebase、不用代理；不在同一个服务器、不是同一个 MC 版本也能经 Firebase 一起听
- 设置在播放器右上角的 ⚙ 里，按类别分开，可以绑定快捷键

更新内容见 [1.8.0 更新日志](docs/CHANGELOG-1.8.0.md)。

## 安装

在 [Releases](https://github.com/Sorihiko/DangoMusic/releases) 下载对应版本的 jar，放进 `.minecraft/mods`，进游戏按 `M`。

| Minecraft | Fabric（另需 [Fabric API](https://modrinth.com/mod/fabric-api)） | Forge / NeoForge |
|---|---|---|
| 1.8.9 | — | `+1.8.9.jar`（Forge 11.15.1.2318，或 Lunar 等客户端） |
| 1.20.1 | `+1.20.1-fabric.jar` | `+1.20.1-forge.jar`（Forge 47.x） |
| 1.21.1 | `+1.21.1-fabric.jar` | `+1.21.1-neoforge.jar` |
| 1.21.10 | `+1.21.10-fabric.jar` | `+1.21.10-neoforge.jar` |
| 1.21.11 | `+1.21.11-fabric.jar` | `+1.21.11-neoforge.jar` |
| 26.1 / 26.1.1 / 26.1.2 | `+26.1.2-fabric.jar` | `+26.1.2-neoforge.jar` |
| 26.2 | `+26.2-fabric.jar` | `+26.2-neoforge.jar` |
| 26.3 | `+26.3-fabric.jar` | `+26.3-neoforge.jar` |

26.2 / 26.3 选 Vulkan 时也能正常显示（3D 歌词会盖在手上）。配置存在 `.minecraft/config/dangomusic/`。登录信息单独存在用户目录里（Windows 是 `%APPDATA%\DangoMusic`，macOS 是 `~/Library/Application Support/DangoMusic`，Linux 是 `~/.local/share/dangomusic`），不会跟着整合包一起导出；同一台电脑上的整合包共用一份登录。

## Spotify

Spotify 不允许第三方程序直接播放它的音频，所以 Spotify 音源的歌是**在你自己的 Spotify App 里放的**（电脑、手机都可以，Spotify Connect），Dango 负责搜索、歌单、红心、切歌，并在游戏里显示歌词（来自 [LRCLIB](https://lrclib.net)，查不到时用网易云的歌词）、封面、Song card 和灵动岛。

- 控制播放需要 **Spotify Premium**
- 每个人要用自己的 Spotify 开发者 App（Spotify 限制一个 Client ID 的用户数）：
  1. 在 [Spotify 开发者后台](https://developer.spotify.com/dashboard) 新建一个 App，API 选 **Web API**
  2. Redirect URI 填 `http://127.0.0.1:43117/callback`
  3. 复制 Client ID，在播放器里切到 Spotify 音源、点"登录"，再点"粘贴 Client ID"，然后在打开的浏览器里登录
  4. 开发模式的 App 只有 App 的主人和在 User Management 里加过的账号能用
- 设置 → 播放 → 其它播放器里的"显示 Spotify 正在放的歌"：打开时，不是从 Dango 开始放的 Spotify 歌（比如在手机上放的）也会显示歌词
- 整合包作者也可以把 `clientId=...` 写进 `.minecraft/config/dangomusic/spotify.properties`（模板见 [spotify.properties.example](spotify.properties.example)）
- Spotify 的歌不能在"一起听歌"里分享

## 构建

需要 JDK 8、21、25，运行 `build-all.bat`，jar 收集到 `dist/`（JDK 不在默认位置时设置 `DANGO_JDK21` / `DANGO_JDK25`）。

<details>
<summary>启用一起听歌（Firebase）</summary>

1. 在 [Firebase 控制台](https://console.firebase.google.com/) 新建项目，开启 **匿名登录**，创建 **Realtime Database**
2. 把 `firebase.properties.example` 复制成 `common/core/src/main/resources/firebase.properties`，填上 `apiKey` 和 `databaseUrl`
3. 数据库规则（也在 [database.rules.json](database.rules.json)，限制了每个字段的类型和长度）：

```json
{
  "rules": {
    "rooms": {
      "$code": {
        ".read": "auth != null",
        ".write": "auth != null && (!data.exists() || data.child('host').val() === auth.uid || data.child('members').child(data.child('host').val()).child('lastSeen').val() < now - 600000)",
        ".validate": "$code.length <= 16 && newData.hasChildren(['host']) && (newData.child('host').val() === auth.uid || newData.child('host').val() === data.child('host').val())",
        "host": { ".validate": "newData.isString() && newData.val().length <= 128" },
        "hostName": { ".validate": "newData.isString() && newData.val().length <= 64" },
        "protocol": { ".validate": "newData.isNumber()" },
        "memberControl": { ".validate": "newData.isBoolean()" },
        "createdAt": { ".validate": "newData.isNumber()" },
        "members": {
          "$uid": {
            ".write": "auth != null && auth.uid === $uid && root.child('rooms').child($code).exists()",
            ".validate": "$uid.length <= 128 && newData.hasChildren(['lastSeen'])",
            "name": { ".validate": "newData.isString() && newData.val().length <= 64" },
            "failedTrack": { ".validate": "newData.isString() && newData.val().length <= 256" },
            "lastSeen": { ".validate": "newData.isNumber()" },
            "$other": { ".validate": false }
          }
        },
        "state": {
          "trackId": { ".validate": "newData.isNumber()" },
          "source": { ".validate": "newData.isString() && newData.val().length <= 16" },
          "nativeId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "mediaId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "albumId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "name": { ".validate": "newData.isString() && newData.val().length <= 1024" },
          "artists": { ".validate": "newData.isString() && newData.val().length <= 2048" },
          "cover": { ".validate": "newData.isString() && newData.val().length <= 4096" },
          "duration": { ".validate": "newData.isNumber()" },
          "pos": { ".validate": "newData.isNumber()" },
          "playing": { ".validate": "newData.isBoolean()" },
          "at": { ".validate": "newData.isNumber()" },
          "$other": { ".validate": false }
        },
        "req": {
          ".write": "auth != null && data.parent().child('members').child(auth.uid).exists() && data.parent().child('memberControl').val() === true",
          "id": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "by": { ".validate": "newData.isString() && newData.val() === auth.uid" },
          "byName": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "op": { ".validate": "newData.isString() && newData.val().length <= 16" },
          "trackId": { ".validate": "newData.isNumber()" },
          "source": { ".validate": "newData.isString() && newData.val().length <= 16" },
          "nativeId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "mediaId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "albumId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "name": { ".validate": "newData.isString() && newData.val().length <= 1024" },
          "artists": { ".validate": "newData.isString() && newData.val().length <= 2048" },
          "cover": { ".validate": "newData.isString() && newData.val().length <= 4096" },
          "duration": { ".validate": "newData.isNumber()" },
          "pos": { ".validate": "newData.isNumber()" },
          "at": { ".validate": "newData.isNumber()" },
          "tracks": { ".validate": "newData.isString() && newData.val().length <= 600000" },
          "$other": { ".validate": false }
        },
        "$other": { ".validate": false }
      }
    },
    "clock": {
      "$uid": {
        ".read": "auth != null && auth.uid == $uid",
        ".write": "auth != null && auth.uid == $uid",
        ".validate": "newData.isNumber()"
      }
    }
  }
}
```

不配置也能构建：局域网 / 内网穿透联机时照样能经房主的游戏一起听，只是不在同一个服务器时没法一起听；只有连同一个 Firebase 项目的人才能经 Firebase 一起听。

不想用 Firebase、想自己架服务器的，可以看第三方的自建服务端 [dango-party-server](https://github.com/Tea-chabai/dango-party-server)（非官方维护）。
</details>

## 说明

使用各音乐平台的非官方接口，仅供个人学习交流，歌曲版权归各平台和版权方所有。

第三方：[Inter](https://github.com/rsms/inter)（OFL 1.1）、[JLayer](https://central.sonatype.com/artifact/javazoom/jlayer/1.0.1)（LGPL）、[JOrbis / Jogg](https://github.com/ymnk/jorbis)（LGPL 2.0+）、[ZXing](https://github.com/zxing/zxing)（Apache 2.0）、Kotlin 标准库（Apache 2.0）。

许可证：[GPL-3.0](LICENSE)
