# Android x86_64 适配记录

更新日期：2026-12-28（同步上游 `CKopoer/BiliSail` `v1.3.4+8` / `b1e26067`）。

## 目标与发布流

Android `x86_64` 独立 split APK 统一采用上游规范目标名 **`android-x64`**，与 `android-arm64`、`android-armv7` 并列进入正式 Release 构建与 CI 流水线（已解除 `tool/android-targets.json` 中的 `"developmentOnly": true` 限制）：

- **包名与版本码**：三个架构共用 `dev.bilisail.bilisail`（开发测试版为 `dev.bilisail.bilisail.test`）、统一签名与 compact `versionCode`（`1.3.4+8` → `13408`，通过 `force-version-code-ignoring-abi=true` 关闭 ABI 偏移）。
- **原生资产**：
  - `libbili_mux.so`：使用 NDK `28.2.13676358`、`x86_64-linux-android24` 与 16 KiB ELF 页对齐交叉编译，输出至 `packages/bili_mux/native/prebuilt/android-x64/`，并随 `assets/bili_mux/x86_64/{COPYING.LGPLv2.1,configure.log,source.txt}` 打包入 APK。
  - `libmpv.so`：来自锁定提交的 `CKopoer/media-kit`（`679e6c44...`）`x86_64` 原生资产；CI 默认开启 `android/patches/media_kit/android-audio.gradle` 的 Docker Buildx 音频补丁构建。在无 Docker 的本地开发主机（如 macOS）可显式传入 `-PbilisailSkipMpvRebuild=true`（默认 `false`，不影响 CI）跳过 Docker 重建并校验/沿用 `media_kit` 锁定 `libmpv.so`。
  - `libsqlite3.so`：通过 `tool/prepare-sqlite-assets.py --target android-x64`（`libsqlite3.x64.android.so`）预拉取并随 Native Assets 打包入 `lib/x86_64/libsqlite3.so`。
  - 其余必需库：`libflutter.so`、`libapp.so`（Release AOT，不含 `kernel_blob.bin`）、`libdartjni.so`、`libmedia_kit_event_loop.so`、`libmediakitandroidhelper.so`。
- **播放与渲染保命策略（E371 车机）**：
  - `packages/bili_player/lib/src/video_decoder_configuration.dart` 在 Android `x86_64`（`Abi.androidX64`）且 `decoding == VideoDecodingMode.automatic` 时，强制 `vo: 'gpu-next'`（规避 E371 不完整 EGL 接口）与 `hwdec: 'no'`（规避 E371 MediaCodec OMX 释放 buffer 崩溃）。
  - `packages/bili_player/lib/src/native_playback_policy.dart` 提供 `configureAndroidX64FastRender`，在 Android `x86_64` 绑定后应用低开销 `gpu-next` 采样与软解参数（`bilinear`、`dither-depth=no`、`deband=no`、`fbo-format=rgba8`、`vd-lavc-fast=yes`、`vd-lavc-threads=4`、`framedrop=decoder+vo`）。

## 本地构建入口

```powershell
./tool/build-download-mux.ps1 -Target android-x64
./tool/build-android-development.ps1 -Target android-x64 -Mode Release
./tool/build-release.ps1 -Target android-x64 -Version 1.3.4+8
```

开发包输出至 `build/development/android-x64/BiliSail-test-x64-release.apk`，正式包输出至 `artifacts/android-x64/release/`。CI 的 `ci.yml` 与 `release.yml` 均包含 `android-x64`，`tool/update-readme-downloads.cjs` 按实际附件自动维护下载表链接。

## 2026-12-28 本地构建与验证记录（`1.3.4+8` / `vc13408`）

- **工具链**：Flutter `3.50.2`（`7ba05ddf9b7af365a5d690bd7c42718d74a17a75` / Dart `3.14.2`）、Android SDK API 36 / Build-Tools `36.0.0` / NDK `28.2.13676358`、Gradle `9.3.1` / AGP `9.1.1` / Kotlin `2.4.10`（通过 `gradlew-serial` 与 `/tmp/elliot-gradle-build.lock` 串行保护）。
- **真实原生封装编译**：`./tool/build-download-mux.ps1 -Target android-x64` 成功产出 `packages/bili_mux/native/prebuilt/android-x64/libbili_mux.so`（`1,460,152` 字节，SHA-256 `7db9f5597332ff798832b6df994dc8fa6d71412d230c868bc34fe94fa8c26496`）。
- **SQLite 原生资产**：`python3 tool/prepare-sqlite-assets.py --target android-x64` 校验通过（上游原始文件 SHA-256 `ff28e78c5b790b3eafc15ceface32c3f5626ef80f622a726c60b0b802825699a`）。
- **开发测试版 Release APK 构建与全量校验**（因当前本机未提供正式发布签名 keystore，按规范使用 `bilisailDevelopmentBuild=true` 构建测试版包名 `dev.bilisail.bilisail.test`，绝不以 debug 密钥签署正式包名）：
  - 产物路径：`build/development/android-x64/BiliSail-test-x64-release.apk`（`84,288,221` 字节，APK SHA-256 `7d27ae09ba5818cf7448555f58560b0df92bc3cf930a93ee095e8fae5f648fc8`）；
  - 身份与不可调试：`package=dev.bilisail.bilisail.test`，`label=BiliSail 测试版`，`versionName=1.3.4`，`versionCode=13408`，`minSdk=24`，`targetSdk=36`，`native-code='x86_64'`，非 debuggable；
  - `apksigner verify` 通过（v2 签名，开发证书 SHA-256 `4eb2e667cff06f3caacb4ba30e3c9467a55eb341605ea2281a1d76a068616868`）；
  - `tool/verify-android-apk.py --target android-x64 --mode release` 全部通过：唯一 `x86_64` ABI、16 KiB LOAD 对齐、`zipalign -c -P 16 -v 4`、8 个必需 `.so`（含 `libapp.so`、`libflutter.so`、`libmpv.so`、`libbili_mux.so`、`libsqlite3.so`）与 `assets/bili_mux/x86_64/*` 齐全、API 28 动态符号全部解析；
  - `Confirm-AndroidDevelopmentApk`、`Confirm-AndroidMediaNotificationResources` 与 `Confirm-AndroidDevelopmentSigning` 全部通过；
  - CI 与工具链测试：`test-ci-build-plan.ps1`（570 项）、`test-android-development.ps1`（56 项）、`test-build-optimization.ps1`、`test-android-version.ps1`（42 项）、`test-android-signing.ps1`（21 项）、`test-android-media-notification.ps1`（25 项）、`test_android_*.py`（12 项）、`node --test`（119 项）全部通过。
- **未验项**：官方正式包签名（需由 CI/用户提供正式 keystore，证书 SHA-256 `19093a34f83ebe38768bfbebc5556e61daaa40e01b0f75a41b1ce55e4b0ab11b`）、Docker Buildx 音频补丁版 `libmpv.so` 构建，以及 E371 实车安装与真机播放验收。
