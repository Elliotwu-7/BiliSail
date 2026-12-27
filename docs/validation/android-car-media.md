# Android 车机媒体会话适配记录

更新日期：2026-11-26。

BiliSail 已接入 Android 标准 `MediaSession`，用于把当前 Bilibili 播放会话提供给车机媒体消费者，并接收媒体按键和显式车机控制命令。适配桥位于 `android/app/src/main/kotlin/dev/bilisail/bilisail/CarMediaBridge.kt`、`CarMediaButtonReceiver.kt` 和 `lib/features/playback/application/car_media_coordinator.dart`。

## 数据与控制路径

```text
PlaybackSession.snapshots / 视频元数据
        ↓
CarMediaCoordinator
        ↓ MethodChannel
Android MediaSession
        ↓
车机媒体消费者 / MediaControl
```

播放标题、作者、分 P、封面地址、时长、播放状态、位置、倍速和能力位会同步到 `MediaMetadata` 与 `PlaybackState`。系统媒体会话的播放、暂停、播放／暂停、上一首、下一首、快进、快退和 seek 回调重新进入当前 `PlaybackSession`；上一首和下一首由当前播放页的导航命令执行，避免绕过工作区和播放代际校验。

进程被系统重建时，`CarMediaButtonReceiver` 只保存有限数量的抬起事件，应用初始化后再交给 Flutter 消费。Android 12 及以上媒体按键 `PendingIntent` 使用可变标志，以保留系统附加的 `KEY_EVENT`；接收器只处理 `ACTION_UP`，避免一次按键执行两次。

保留了一个显式扩展广播：

```text
action: dev.bilisail.bilisail.car.CONTROL
extra cmd: play / pause / toggle / next / prev / seekForward / seekBack
```

该广播用于车机适配联调，最终仍由 `PlaybackSession` 执行。播放页没有活动会话时，命令只进入有界队列，下一次初始化时消费。

## 31081 设备验证

设备：`frp.lynkco.love:31081`，型号 `E371`，Android 13 / API 33，实际 ABI 为 `x86_64`。安装的本地 Release 测试包为 `dev.bilisail.bilisail.test`，版本 `1.2.4` / `versionCode 12401`。安装使用 `adb install -r`，未卸载应用、清除数据或修改 `system`、`vendor` 分区。

已确认：

- 应用可启动，`BiliSail` MediaSession 为 `active=true`，flags 为 `3`，带有媒体按键 PendingIntent；
- Manifest 注册了 `android.intent.action.MEDIA_BUTTON` 和 `dev.bilisail.bilisail.car.CONTROL`；
- 车机系统能够列出 `dev.bilisail.bilisail.test/BiliSail` 会话；
- 自定义车机广播可以唤起应用进程，未观察到 BiliSail 崩溃；
- 设备同时存在车机 `ecarx.xsf.mediacenter` 和网易云 `com.netease.cloudmusic.iot` 会话，说明系统媒体会话列表和车机消费者可用。

本次设备停留在 BiliSail 首页，尚未完成登录后打开真实 Bilibili 视频的播放烟测，因此当前 `dumpsys media_session` 中 BiliSail 的 metadata/state 仍为空。需要在有可播放视频的会话中再次确认标题、作者、封面、时长、播放状态和进度是否进入车机小窗，并验证播放／暂停／切歌和进程重建后的媒体键闭环。

2026-11-02 重新构建了包含动态礼让逻辑的 x86_64 Release APK：`build/development/android-x86_64/BiliSail-test-x86_64-release.apk`，SHA-256 为 `6f48761bc4fa11369b7c550c509ff93f74a7e009dee9224b1fd80dea8642f78a`，包名 `dev.bilisail.bilisail.test`，版本 `1.2.4` / `versionCode 12401`。构建、APK 校验和脚本语法检查已通过。31081 上的小脚本已经覆盖并重新注入；75MB APK 的 ADB 大文件传输在 FRP 通道约 64KB 写入处出现协议错误，因此 APK 覆盖安装仍待稳定传输通道，未执行卸载或清数据。

## 与网易云私有适配的边界

当前实现是 Android 标准媒体会话适配，不包含网易云 2.0.617 所使用的 EAS 权限绕过、XSF Binder 注册、MediaControl 私有媒体源登记、媒体源认领或控制源选择。仓库没有这些专有 SDK、Binder 接口或可复现的正式 APK 基线，不能据此声称已经完成同等私有协议适配。

如果标准 `MediaSession` 在实车小窗中不能显示 BiliSail，需要提供目标车机的 EAS／XSF 接口定义、专有 SDK 或可分析的正式 APK，再单独实现私有媒体中心注册；继续刷新 Android `MediaSession` 数据不能替代这条链路。


## XSF / MediaControl 私有适配

标准 `MediaSession` 不能改变 XSF 当前选中的媒体源。本次适配增加了一个可选的运行时桥：`CarMediaCoordinator` 在 Android 播放会话变化时，通过 `CarMediaBridge.setXsfPayload` 将状态原子写入应用自己的缓存文件 `cache/car_media/xsf_payload.json`。在有 root Frida worker 的车机上，原生桥同时把同一份 JSON 镜像到 `/data/local/tmp/wyyyy_frida/bilisail_payload.json`，解决 XSF/MediaControl 与应用 UID 不同而无法遍历应用私有目录的问题。原生桥会覆盖写入实际安装包名，因此开发测试包和正式包共用同一套 Dart 逻辑。

APK 内的 `assets/car_media/inject_xsf_session_bilisail.js` 运行在 `ecarx.xsf.mediacenter`，使用车机已有的 `EasMediaSession` 注册 BiliSail 会话、发布 `PlaybackInfo`/`PlaybackState`、请求媒体中心焦点，并把 XSF 控制命令转成 `dev.bilisail.bilisail.car.CONTROL`。`inject_mediacontrol_bilisail.js` 运行在 `com.flyme.auto.mediacontrol`，维护 BiliSail 音源列表和当前 `MediaInfoDataSource`，让小窗读取到同一个会话。

脚本属于车机运行时适配，不修改系统分区或系统 APK。目标进程由已有 root Frida worker 注入；手动联调可在仓库根目录执行：

```sh
./tool/car_media/deploy-frida-bridge.sh frp.lynkco.love:31081
```

脚本会把两个适配器放入 `/data/local/tmp/wyyyy_frida/` 并注入当前已运行的 XSF/MediaControl 进程。目标进程重启后需要重新注入；正式集成应把这两个目标加入现有 worker 的进程重启恢复表，同时保留 EAS 注入在 `com.ecarx.sdk.openapi` 的顺序。

方向盘路径是 `XSF selected source → XSF controller → BiliSail CarMediaButtonReceiver → PlaybackSession`。音源仲裁按当前实际播放者进行：XSF 先检查活动的 MediaSession、AudioPlaybackConfiguration 和车机音频 owner；网易云、蓝牙、USB 或其他已知音源处于播放状态时，BiliSail 写入 `mediacontrol_foreign_owner.txt`、发送一次 `yield`，停止更新 XSF/小窗并抑制 BiliSail 控制转发。外部 owner 消失后，只有新鲜的 BiliSail payload 且 BiliSail 进程仍存活时才重新请求焦点、更新 selected owner 和小窗。MediaControl 侧对 `updatedAtMs` 强制执行 30 秒新鲜度检查；缺少时间戳或已过期的 `playing=true` 缓存不会重新抢占小窗。这个规则对应网易云脚本的礼让语义，避免旧缓存把方向盘和小窗错误地切回 BiliSail。

31081 的运行时联调已验证礼让分支：设备同时有网易云会话时，`inject_xsf_session_bilisail.log` 出现 `foreign owner marker owner=com.netease.cloudmusic.iot`、`control=yield` 和 `neutralize apple token ... foreignOwner=com.netease.cloudmusic.iot`；BiliSail heartbeat 为 `reason=yield-foreign-audio-timer`，而不是 BiliSail push。停止外部 owner 并让 BiliSail payload/进程恢复后，日志出现 `register ok pkg=dev.bilisail.bilisail.test`、`token ready`，heartbeat 恢复为 `reason=timer ... playing=true`，selected owner 文件为 `dev.bilisail.bilisail.test`。这验证了脚本层的双向礼让；实体方向盘按键和真实视频音频仍需在车上执行最终验收。

2026-11-02 在 31081 复现并修复了一条“占死 XSF”的路径：MediaControl watchdog 在 `latestMediaInfoBean` 为空时无条件重绑缓存的 `lastPlaybackInfo`，启动时的 `boot-last` 也会复活旧对象；而 BiliSail payload 已经是过期的 `playing=true`。修复后，`watchdog`、`boot` 和 `field g` 恢复路径统一要求 payload 的 `updatedAtMs` 在 30 秒内且仍为 playing；当前 owner 已过期时会丢弃缓存恢复对象。重新注入 31081 后，XSF 日志出现 `force payload paused reason=app-not-running`、`neutralize framework media session`、`neutralize cold-paused token`，MediaControl 没有 selected owner，`dumpsys media_session` 中也没有 BiliSail 会话。

当前脚本基于车上已验证的 Flyme-NET E371 类名和 `EasMediaSession` 接口，仍需在每次车机系统升级后重新核对混淆类。它不代表普通 APK 获得了 `signature|privileged` 的 EAS 权限；权限绕过和进程注入由车机侧的 LKStore FridaHub（或旧版手动 root worker）完成。

## LKStore 统一总线（FridaHub）与 HTTP API `:39092` 双通道接入

为摆脱手动 `deploy-frida-bridge.sh` 与独立 `wyyyy_frida` 注入循环，避免与网易云/汽水/EvilToad 等多车机应用重复注入同一个目标进程，BiliSail 已接入 LKStore 统一车机总线与本地 HTTP API，实现受控多槽位托管与退出释放：

- **双通道客户端**：`android/app/src/main/kotlin/dev/bilisail/bilisail/LkStoreFridaClient.kt`
  1. **首选 Unix 域总线**：连接抽象命名空间套接字 `@site.lynkco.shop.vehicle.v1`，先校验对端内核 `SO_PEERCRED` 为 `uid == 0`（防止非特权进程冒充），发送 NDJSON `hello`（检查 `canFrida && fridaReady`）后依次调用 `frida_ensure` 托管三个受控槽位。
  2. **可选 HTTP API 回退**：当 Unix 总线不可用或未就绪，且应用 `SharedPreferences("lkstore_api_prefs")` 中已配置配对后的 `bearer_token` 时，回退至 `POST http://127.0.0.1:39092/v1/vehicle/frida/ensure`（`Authorization: Bearer <token>`）；退出时调用 `POST /v1/vehicle/frida/release`。
  3. **无 LKStore 优雅降级**：在手机、平板或未部署 LKStore FridaHub 的旧车机上，不抛异常、不阻塞主流程，按 30 秒退避（`UNAVAILABLE_BACKOFF_MS = 30_000L`）静默重试；`releaseAll()` 保持无副作用。
- **三个受控槽位与刷新策略**：

| 槽位（`slot`） | 目标进程（`target`） | 类型与作用域 | `startCommandKey` | `readyMarker` |
| --- | --- | --- | --- | --- |
| `eas_auth_bypass` | `com.ecarx.sdk.openapi` | `builtin=true` / `persistent` / `all_users` | `eas_service` | 服务端内置 |
| `bilisail_mc` | `com.flyme.auto.mediacontrol` | `assets/car_media/inject_mediacontrol_bilisail.js`（Base64 + `scriptSha256`）/ `persistent` / `foreground_user` | `mediacontrol` | `[frida][mc-source-bind] hooks ready` |
| `bilisail_xsf` | `ecarx.xsf.mediacenter` | `assets/car_media/inject_xsf_session_bilisail.js`（Base64 + `scriptSha256`）/ `persistent` / `foreground_user` | 无 | `[frida][xsf-safe] hooks installed` |

  - 三槽位全部就绪（`allReady == true`）后按 5 分钟周期（`REFRESH_READY_MS`）保活刷新；任一槽位未就绪（部分就绪）按 45 秒周期（`RETRY_PARTIAL_MS`）重试；`frida_ensure` 单次读取超时为 20 秒（匹配 `waitMs=8000` 与启动/重绑余量）。
- **生命周期与并发隔离**：
  - `CarMediaBridge` 将轻量 `xsf_payload.json` 读写队列（`bilisail.car-media`）与 FridaHub IPC 队列（`bilisail.lkstore-frida`）解耦，避免首次注入或目标拉起耗时阻塞播放状态落盘；
  - `initialize` 与 `setXsfPayload` 在后台触发 `ensureIfDue()`，`close()` 在清理 payload 后串行触发 `releaseAll()`（按 `bilisail_mc` → `bilisail_xsf` → `eas_auth_bypass` 顺序释放，共享槽位由 FridaHub 引用计数保护）。
- **Manifest 与网络安全配置**：
  - `AndroidManifest.xml` 在 `<queries>` 中增加 `<package android:name="site.lynkco.shop" />`；
  - 新增 `android/app/src/main/res/xml/network_security_config.xml`，保持全局 `cleartextTrafficPermitted="false"`，仅放行本机回环 `127.0.0.1` 与 `localhost` 的明文 HTTP，确保 Android 9+（API 28+）可正常访问 `:39092` 回退端点而不弱化任何外部 HTTPS 校验。
- **无 `su` 健壮性与复合热重绑修复**：
  - `CarMediaBridge` 除写入应用私有 `cache/car_media/xsf_payload.json` 外，同时原子镜像至免 root 的 `externalCacheDir/car_media/xsf_payload.json`；`/data/local/tmp/wyyyy_frida/bilisail_payload.json` 先尝试直接原子写入，再回退带权限设置（目录 `755`、文件 `644`）与 30 秒退避的 `su` 镜像，`clearXsfPayload()` 同样遵守退避避免在无 `su` 设备反复卡顿。
  - `inject_mediacontrol_bilisail.js` 与 `inject_xsf_session_bilisail.js` 均已补齐直接读回退路径（同时覆盖 `dev.bilisail.bilisail.test` 与 `dev.bilisail.bilisail` 的外置/私有缓存，按 `updatedAtMs` 选最新并动态同步有效包名），且移除了按磁盘 `bilisail_*_instance.txt` PID 跳过 Hook 的逻辑，改为仅限当前 Frida JS runtime 作用域的 `globalThis` 守卫，确保 FridaHub 复合包重建或 `frida_release` 后同 PID 热重绑时必定重装全部 Hook 并输出 `readyMarker`。

### 2026-11-26 离线单测与 x86_64 正式版／测试版构建验证（`1.2.4+4` / `vc12404`）

- **MediaControl 稳态日志去刷屏优化**：修复 `inject_mediacontrol_bilisail.js` 中 `WATCHDOG_INTERVAL_MS = 2500` 大于 `thrLog` 1500ms 阈值导致空闲/外部音源态每 2.5 秒刷屏写盘的问题；对 `watchdog idle`、`watchdog yield foreign` 与 `watchdog release stale BiliSail` 引入 `logWatchdogSteady` 状态去重（摘要变化立即输出，稳态每 `300000ms` 最多输出一次；切回 BiliSail 活跃刷新/抢占时重置去重状态）。
- **脚本语法检查**：`node --check` 校验 `inject_mediacontrol_bilisail.js` 与 `inject_xsf_session_bilisail.js` 均通过。
- **Android Kotlin 单元测试**：`./gradlew :app:testDebugUnitTest --no-daemon` 通过，`LkStoreFridaClientTest` 7/7 用例全部 PASS（0 失败 / 0 跳过），覆盖 Unix Bus 全就绪与 5 分钟刷新、部分就绪 45 秒退避重试、HTTP API `:39092` Bearer 回退、无 LKStore 30 秒优雅降级、Unix/HTTP `releaseAll()` 释放与退避重置，以及打包内两份 Frida 脚本的 `readyMarker`、体积、热重绑与稳态日志去重校验。
- **x86_64 正式发布包构建与校验（`dev.bilisail.bilisail`）**：`pubspec.yaml` 升级至 `1.2.4+4`，以 `--no-daemon` 模式及本机官方 PKCS12 签名构建 `build/release/android-x86_64/BiliSail-1.2.4+4-android-x86_64.apk`（`versionName=1.2.4` / `versionCode=12404`，名称 `BiliSail`，非 debuggable，仅含 `x86_64` ABI 与 AOT `libapp.so` / `libflutter.so` / `libmpv.so` / `libbili_mux.so`）；`apksigner verify` 通过，证书 SHA-256 为 `19093a34f83ebe38768bfbebc5556e61daaa40e01b0f75a41b1ce55e4b0ab11b`；APK SHA-256 为 `d0b6164ec21b7ce8aef363ef43f63f7c4987b8970b555a7a63bff4faeb59474f`。
- **x86_64 开发测试包构建与校验（`dev.bilisail.bilisail.test`）**：清除发布签名环境变量后以 `bilisailDevelopmentBuild=true`、`--no-daemon` 模式构建 `build/development/android-x86_64/BiliSail-test-x86_64-release.apk`（`versionName=1.2.4` / `versionCode=12404`，名称 `BiliSail 测试版`，非 debuggable，仅含 `x86_64` ABI）；`apksigner verify` 通过，开发证书 SHA-256 维持 `4eb2e667cff06f3caacb4ba30e3c9467a55eb341605ea2281a1d76a068616868`；APK SHA-256 为 `2ad776b45de10ebe77576798c14444cfebe2ea366a1158e6d0ff7591a508778d`。
- **实车未测项**：本次按统筹安排未操作车机 ADB，待统筹端统一推送至目标车机后执行实车验收。

## LKStore 线上同步更新提醒（Wave 9 · `1.2.4+5` / `vc12405`）

为在车机端提示用户及时更新 LKStore（`site.lynkco.shop`）且绝不打扰普通手机/平板用户，新增了 Android 原生线上同步更新检测模块 `android/app/src/main/kotlin/dev/bilisail/bilisail/LkStoreUpdateChecker.kt`，并在 `MainActivity` 启动后通过后台守护线程异步触发：

- **跨端静默门控**：先检查本机是否安装 `site.lynkco.shop`；普通手机/平板未安装时在读取 `ContentProvider`、网络或 `SharedPreferences` 之前即刻静默返回 `null`，零请求、零弹窗。`AndroidManifest.xml` `<queries>` 已声明 `<package android:name="site.lynkco.shop" />` 与 `<provider android:authorities="site.lynkco.shop.identity" />`。
- **线上同步与单次 IO 回退**：后台 GET `https://shop.lynkco.store/api/update/check?packageName=site.lynkco.shop&versionCode=<installedVc>&channel=production`（8 秒超时；若从 `content://site.lynkco.shop.identity/device` 读到真实非占位 `deviceKey` 则可选透传，绝不伪造）。仅在传输层 `IOException`（DNS/连接/超时/TLS）时回退 `https://lynkco.store/api/update/check?...` 重试一次；HTTP 4xx/5xx 或业务 `code != 0` 不回退。
- **防误报、节流与去重**：
  - 仅在 `code == 0 && data.found && data.published && data.hasUpdate && latestVersionCode > 0 && latestVersionCode > installedVc` 时提醒（如本地 `2.2.27/vc2227` 高于线上 `1.0.110/vc210` 绝不误报）；
  - 每次进程冷启动最多自动检查一次，且距上次成功检查满 12 小时才重检（本机 `site.lynkco.shop` 已装 `versionCode` 变化时立即重检）；
  - 点击「稍后再说」写入 `SharedPreferences("lkstore_store_update_prompt")`（`dismissed_version_code` / `dismissed_at_ms`），同线上版本 24 小时内不再打扰，线上发布更高 `latestVersionCode` 立即重新提醒。
- **前端弹窗与安全底线**：`MainActivity` 仅在前台可见时弹出轻量原生 `AlertDialog` 展示当前版本 → 线上最新版本与 `releaseNotes`；主按钮「前往 LKStore 更新」通过 `getLaunchIntentForPackage("site.lynkco.shop")`（附加 `lkstore_open_update=true`、`lkstore_source_package=<packageName>`、`FLAG_ACTIVITY_NEW_TASK`）跳转，失败回退浏览器打开 `https://shop.lynkco.store`。不自动下载或静默安装 APK。
- **2026-11-26 离线单测与 `1.2.4+5` 双包构建校验**：
  - `./gradlew :app:testDebugUnitTest --no-daemon` 全量通过：**14/14 PASS**（`LkStoreFridaClientTest` 7/7 + `LkStoreUpdateCheckerTest` 7/7，0 失败 / 0 跳过）；
  - **正式版 `dev.bilisail.bilisail`（`vc12405`）**：`build/release/android-x86_64/BiliSail-1.2.4+5-android-x86_64.apk`，APK SHA-256 `85af20e021b9e56fa8248c5d8b272c1d8e44d0458570cf39bd46365efb40145d`，官方证书 SHA-256 `19093a34f83ebe38768bfbebc5556e61daaa40e01b0f75a41b1ce55e4b0ab11b`；
  - **测试版 `dev.bilisail.bilisail.test`（`vc12405`）**：`build/development/android-x86_64/BiliSail-test-x86_64-release.apk`，APK SHA-256 `159494251310e016dfccafa458537b50667ebb90f6bccba6648e7e318b55200d`，本地开发证书 SHA-256 `4eb2e667cff06f3caacb4ba30e3c9467a55eb341605ea2281a1d76a068616868`；
  - 按统筹安排未操作车机 ADB，实车端到端弹窗与跳转验收待统一推送后完成。

## 2026-12-28 上游 `v1.3.4+8` 合并与 `audio_service` 共存架构

上游 `CKopoer/BiliSail` `v1.3.4+8` 引入了 `audio_service` 统一承载 Android 后台播放通知、标准 `MediaSession` 与系统 `MEDIA_BUTTON` 路由（`MainActivity : AudioServiceActivity()`、`com.ryanheise.audioservice.AudioService`、`com.ryanheise.audioservice.MediaButtonReceiver` 与 Flutter 侧 `PlaybackSystemMediaController`）。为彻底避免双 `MediaSession` 抢焦点与双 `MEDIA_BUTTON` Receiver 触发重复命令，本次同步对车机媒体桥做了职责收口与状态对齐：

- **标准通道归上游 `audio_service`**：`AndroidManifest.xml` 中仅保留 `com.ryanheise.audioservice.MediaButtonReceiver` 监听 `android.intent.action.MEDIA_BUTTON`；`CarMediaBridge.kt` 移除自建的 Android `MediaSession`，不再与 `AudioService` 竞争系统媒体会话与音频焦点。
- **私有车机通道归 `CarMediaBridge` + `CarMediaButtonReceiver`**：
  - `CarMediaButtonReceiver` 在 `AndroidManifest.xml` 中仅注册显式广播 `dev.bilisail.bilisail.car.CONTROL`（`play` / `pause` / `toggle` / `next` / `prev` / `seekForward` / `seekBack`），将 XSF / MediaControl 转发的方向盘与小窗控制命令通过有界队列路由至 `CarMediaCoordinator`；
  - `CarMediaBridge` 专注负责 `xsf_payload.json` 原子落盘（`cache/car_media/`、`externalCacheDir/car_media/` 与带 30 秒退避的 `/data/local/tmp/wyyyy_frida/bilisail_payload.json` 镜像）及独立队列（`bilisail.lkstore-frida`）托管 `LkStoreFridaClient` 三个受控槽位；
  - `CarMediaCoordinator` 同时监听 `PlaybackSession` 与 `PlaybackSession.snapshots`，与上游 `PlaybackSystemMediaController` 共享同一 `PlaybackSession` 单一状态源，确保车机 XSF 控制命令执行后，XSF payload 与 `audio_service` 系统通知状态严格同步。
- **2026-12-28 离线验证（`1.3.4+8` / `vc13408`）**：
  - `gradlew-serial :app:testDebugUnitTest -Ptarget-platform=android-x64 --no-daemon`：**36/36 PASS**（8 个测试套件全过，含 `LkStoreFridaClientTest` 7/7、`LkStoreUpdateCheckerTest` 7/7 及全部上游原生单测）；
  - `CarMediaTaskQueueTest.java`：**3/3 PASS**；
  - `flutter test test/features/playback/car_media_coordinator_test.dart`：**PASS**；
  - `node --check` 校验 `inject_mediacontrol_bilisail.js` 与 `inject_xsf_session_bilisail.js`：**PASS**；
  - 产出 `build/development/android-x64/BiliSail-test-x64-release.apk`（`vc13408`），`aapt dump xmltree` 已证实 Manifest 仅 `com.ryanheise.audioservice.MediaButtonReceiver` 注册 `MEDIA_BUTTON`、`CarMediaButtonReceiver` 仅注册 `dev.bilisail.bilisail.car.CONTROL`，`<queries>` 含 `site.lynkco.shop` 与 `site.lynkco.shop.identity`，`networkSecurityConfig` 与两份 Frida JS 资源完整打包且 SHA-256 与源码一致；
  - 未操作车机 ADB，实车 XSF 小窗显示、方向盘控制、`audio_service` 联动及 LKStore 更新弹窗仍待实车验收。
