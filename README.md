# 云听 CloudMusic

云听是一个独立开发的 Android 音乐播放器，采用 Material 3 Expressive 界面。支持在设置中切换网易云音乐、QQ音乐、酷狗音乐、汽水音乐及导入 JS 音源。云听与上述平台无隶属关系，在线播放以服务端实际开放的音源及账号权限为准。

## 音乐模式

- 网易云音乐保留现有账号、推荐、歌单和评论功能。
- QQ音乐、酷狗音乐提供歌曲搜索、可用播放地址和歌词；QQ部分接口和曲目需要官方账号授权，部分关键词可能受平台限制。
- QQ音乐提供手机号验证码登录和官方网页登录，区分网页会话和音乐播放票据，由账号接口验证登录结果。
- 汽水音乐提供手机号验证码和官方二维码登录。短信仅在本人点击获取时请求，平台要求的安全验证仍需本人完成；扫码需要使用已登录的抖音确认。关键词搜索接入 PC 接口，是否返回结果取决于当前授权和平台服务。搜索框也支持官方歌曲分享链接或歌曲 ID，读取资料、歌词与平台公开的无加密音频。
- JS 音源在「设置 → JS 音源」导入和切换，支持 MusicFree `module.exports` 与 LX 初始化/请求协议的常见接口。具体能力由脚本决定，其他依赖或协议扩展可能需要适配。脚本不能读取应用账号 Cookie 或任意本地文件，网络及媒体地址使用 HTTPS。
- 模式切换保留当前播放队列，每首歌按自身平台解析；搜索历史和结果按模式隔离。平台账号歌单暂不跨平台同步。

JS 协议参考：[LX 自定义源](https://lxmusic.toside.cn/desktop/custom-source)、[MusicFree 插件](https://musicfree.catcat.work/plugin/protocol.html)。示例脚本位于 `app/src/main/assets/music-source/`，其中 `example.invalid` 地址仅演示协议，需要替换成有权访问的实际服务地址。

横屏首页使用双栏，搜索结果随可用宽度排列，导航胶囊移至左侧，为短窗口和软键盘保留更多空间。

## 安装

在 [GitHub Releases](https://github.com/4c304af/cloudmusic/releases) 下载 APK。Android 包名为 `io.github.cloudmusic.expressive`，最低支持 Android 8.0。

## 构建

使用 JDK 17 和 Android SDK Platform 37，在项目根目录执行 `gradlew.bat :app:assembleRelease`（Windows）或 `./gradlew :app:assembleRelease`。APK 输出在 `app/build/outputs/apk/release/`。

设备协议测试使用 `:app:assembleDebugAndroidTest`，运行 `app.yunting.expressive.SourceSmokeInstrumentation`。默认测试 JS 协议、解析、歌词、并发与恢复，不将演示地址视为实际播放验证。可传入 `-e accountOnly true` 检查平台授权，`-e phoneOnly true` 检查短信响应解析和无号码设备会话（不会发送短信），`-e platformOnly true` 检查真实网络，或 `-e widgetOnly true` 检查小组件尺寸、真实 PendingIntent 和媒体会话控制。账号授权后的搜索与播放还需要本人完成官方登录后验证。

音频指纹组件的来源见 [NOTICE.txt](app/src/main/assets/audio-fingerprint/NOTICE.txt)。
