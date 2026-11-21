# E371 卡顿与登录持久化排查

日期：2026-11-19。用户反馈 22603 上登录无法保留、首页／切页／播放都卡，并明确授权在局域网设备安装测试。本轮只覆盖 `dev.bilisail.bilisail.test`，没有清除应用数据、改正式包凭据、改 system/vendor 文件或系统 APK。

## 设备与结论边界

- 原设备 `frp.lynkco.love:22603` 安装正式版 1.2.4 / 12402。先前读到用户 10 的安全存储为空，未取得成功扫码后的对照；随后连接被拒绝。这不能单独说明谁删除了凭据。
- 局域网设备 `192.168.31.160:15559` 报告 E371 / Android 13 / x86_64 / 用户 10，但显示设备为 QEMU Monitor，GPU 为 Mesa virgl，用户标识为 E371Desktop。这是虚拟化车机环境，不是 22603 的实车性能替代。
- 此环境独立原生探针验证 RSA 与 AES 都失败：`ProviderException -> KeyStoreException(10)`。系统底层错误为 `ErrorCode(-49)`，厂商服务持续报告 `Not initialized`。一次 KeyMaster 重启后报告 `Fail to load TA`；重新连接 Keystore 后仍不可用，停止系统侧尝试。服务保持运行，没有改动配置、密钥库或系统文件。
- 因此不能把“改用 AES”当作该虚拟机的修复方案，没有软件明文存储回退，也不能声称虚拟机登录持久化已修好。11 月 20 日在另一台真实 E371 上验证的独立 AES 方案见文末，不能混为该虚拟机的结果。探针只使用随机 UUID 的合成密钥别名，结束后清理别名并卸载诊断包；[源码和用法](../../tool/validation/android_keystore_probe/README.md)。

启动日志出现 `Skipped 109 frames`，只能证明启动存在一次长帧。安全存储初始化在插件 worker 上，不能仅凭两条日志同时出现，就认定它导致全部界面卡顿。

## 本次应用改动

### 媒体同步不再阻塞平台主线程

[CarMediaBridge](../../android/app/src/main/kotlin/dev/bilisail/bilisail/CarMediaBridge.kt)原来在默认 MethodChannel 主线程同步创建目录、写 JSON、重命名和启动 `su`。当前把这些操作交给专用串行 worker：

- [CarMediaTaskQueue](../../android/app/src/main/java/dev/bilisail/bilisail/CarMediaTaskQueue.java)最多保留一个正在执行的任务和一个最新待执行任务，旧进度被合并，不建立无界进程或任务队列。
- 应用缓存用 `AtomicFile` 发布；root 桥接文件先写临时文件再重命名，不让消费者读取半份 JSON。
- root 命令在 worker 等待，最多 1.5 秒，然后终止进程并关闭流；保留 API 24 的进程终止兼容分支。
- 清理与写入串行，关闭时拒绝新任务，最后清理本次桥接状态并关闭 executor。标准 MediaSession 和方向盘命令仍保留在主线程。

这能消除一条确定的播放期间主线程 I/O 路径，但不代表未播放时的首页掉帧已经消除。没有更改视频解码方式、关闭弹幕或降低画质。

### 安全存储失败不自动重置

[SystemCredentialStore](../../lib/core/storage/credential_store.dart)显式使用 `AndroidOptions(resetOnError: false)`，保留原 RSA/AES 算法、命名空间与其他平台选项，避免插件在读取错误时删除凭据。

写入双槽时先回读新快照，再切换并回读 active 指针，未回读到预期值就报错，不向上层报告保存成功。该检查验证插件读写一致性，不等同于断电后 fsync 验收。没有引入普通文件凭据、算法迁移或重建旧密钥。

## 可重复检查

原生队列的合并、非主线程执行、异常后继续、最终清理顺序及关闭拒绝新任务可独立运行：

```sh
mkdir -p build/validation/car-media-tests
javac -d build/validation/car-media-tests \
  android/app/src/main/java/dev/bilisail/bilisail/CarMediaTaskQueue.java \
  tool/native_tests/CarMediaTaskQueueTest.java
java -cp build/validation/car-media-tests dev.bilisail.bilisail.CarMediaTaskQueueTest
```

宽屏基准使用真实 router、页面、内存封面和 fake 数据，排除账号、网络与 Keystore，覆盖首页滑动与侧栏切换，记录 UI/raster/total 帧耗时：

```powershell
./tool/test-android-primary-switch.ps1 -DeviceId 192.168.31.160:15559 `
  -Target android-x86_64 -Scenario wide-performance -Label e371-fixed -SkipMuxBuild
```

脚本先保存普通入口 Release，再安装 Profile fixture，使用 `--keep-app-running`；测试结束在 `finally` 中覆盖恢复普通入口，不卸载测试包。

## 已完成与待验

- 52 项登录／存储定向测试、3 项原生队列测试通过。新增覆盖丢失快照写入、丢失 active 指针写入和登出标记优先级；源文件定向静态分析通过。
- `tool/check.ps1 -EnforceLockfile` 的打包边界、格式与静态分析通过；根测试受本机原生窗口焦点、TLS fixture 校验、下载文件系统等失败阻塞，未宣称全量通过。详细输出保存在 `build/validation/e371-performance/full-check.log`。
- 修复版 x86_64 开发 Release 1.2.4+2 / 12402 构建成功，同原开发证书覆盖安装成功。`tool/check.ps1 -Stage PackageTests -SkipPub` 四包共 713 项通过；10 项 mux 原生用例因没有 `BILI_MUX_LIBRARY` 跳过，不计为原生通过。
- 宽屏 Profile fixture 运行通过并自动恢复普通 Release 入口。设备报告 60 Hz；5 轮共 20 次侧栏切换、10 次拖动的 `FrameTiming` 中，UI 中位数 0.63–1.15 ms，raster 中位数 2.22–3.58 ms，拖动 total p95 为 10.10–10.90 ms。回首页有 8/101 帧 total 超过 16.7 ms，最高 30.59 ms，未宣称所有尖峰已消除。机器可复现数据为 `build/validation/wide-performance-e371-fixed.json`。
- 初步 SurfaceFlinger 滑动采样有长帧尖峰，但大部分呈现间隔接近 60 Hz。临时关闭 Impeller 未显示稳定收益，已恢复默认；没有把该开关写入 Manifest。
- 普通入口公开视频烟测中，播放进度从 56.5 秒推进到 59.5 秒，观察间隔 3 秒；线程列表确认 `bilisail.car-media` worker 存在。没有进行账号写操作。此项不替代音画观感或高码率视频长期验收。
- 最终测试包 SHA-256：`cd2bb88a5ea338fe2c27163de899beab4752c0038d0f5b580876aafead668db4`；校验为 x86_64、非 debuggable 的开发 Release，未上传发布。普通入口已恢复，诊断包和 Flutter 端口转发已清理，设备临时常亮设置已恢复原值。
- 仍需 22603 实车复测，特别是成功扫码后跨进程恢复、真实视频音画与主线程热点、持续滑动及车机媒体消费。虚拟机的 TA 故障不能通过本次应用改动恢复。

## 2026-11-20：22603 安全存储故障复现

22603 的正式版安全存储在打开前含 `bilisail.web_session.v1.a` 和 active 两项。启动旧版复现时，插件日志显示 `InvalidKeyException: Failed to unwrap key`，底层 `IllegalBlockSizeException` / KeyMint `ErrorCode(-1000)`；旧插件把该故障误判为算法变更，尝试迁移后触发重置，存储文件由 2049 字节变为空。**这次启动复现导致已有登录数据被清除**，并非用户主动退出。原凭据无法通过本次操作恢复，需要重新扫码。

在独立测试包用户 10 下使用合成数据和随机密钥，验证系统 RSA 和 AES 的生成与跨进程使用：RSA 生成成功、跨进程解包失败，AES-GCM 加密数据跨进程解密成功；合成密钥和探针包已清理。该结果仅覆盖同次系统运行下的进程重启，不能外推为断电重启、其他设备或虚拟 E371 上均可用。

固定插件的 AES 路径又遇到另一处真实问题：插件强制设置 `setUnlockedDeviceRequired(true)`，而这台无密码车机的用户解锁密钥不存在，实际返回 `User ECDH key missing`。因此没有采用插件的 AES 模式。

新实现仅在 Android 型号 `E371`、支持 `x86_64`、且该用户没有锁屏密码时，使用独立命名空间的系统 Keystore AES-GCM；一旦该命名空间已有数据，后续锁屏配置变化也继续使用它，避免回退到旧账号。其他设备继续使用原加密方式。原生适配不设置 `setUnlockedDeviceRequired`，也不要求输入密码；密钥仍由系统 Keystore 管理，每次加密使用随机 IV 和 GCM 完整性校验，密码凭据仅以密文写入私有存储并同步提交。加解密和文件操作在专用 worker 上执行。

原 RSA 存储不会被自动删除：可读时写入新安全槽后保留旧槽，不可读时提示错误；重新扫码成功后使用新槽。退出时先持久化新槽的退出标记，再处理旧槽，即使旧槽删除失败也不允许恢复旧登录。新存储不可用时不会退回明文或无条件忽略错误。

22603 上使用相同签名的独立 `dev.bilisail.bilisail.test` Profile 测试入口，先写入合成会话、结束应用进程，再重新启动读取；两次运行均通过。测试结束清理合成数据并覆盖恢复普通 Release 测试入口。新增离线回归还覆盖旧槽可读时的安全复制、旧槽删除失败时退出标记优先、所选 AES 槽缺失时禁止回退旧账号、其他设备继续使用原存储，共 56 项登录相关定向测试通过。尚未验证真实扫码后的长期登录、车辆断电重启或对正式包的覆盖升级。

## 2026-11-20：局域网扫码失败与测试版更新隔离

覆盖安装 SHA-256 为 `17ddf899a2168378da8087f447e93b2ac9990df985f3519f7a275e154e87026d` 的普通 Release 后，用户反馈扫码仍然失败，同时提示更新。读取 `192.168.31.160:15559` 用户 10 的 UI，确认显示“登录未完成，请重试；无法安全保存凭据时不会保留登录”。同次设备日志中 `AmdKeyMasterDevice: Not initialized` 持续出现。此前“安装成功／首页可用”并不等于账号登录可用；不能在已知密钥服务故障下继续让用户反复扫码验收。

- Android AES 存储新增无凭据的可用性检查，使用实际 Keystore 别名加解密随机合成数据，不写会话文件、不删除或替换既有密钥。扫码请求前先执行；网页会话提交也经过同一检查。检查超时为 10 秒，取消后不发起迟到的二维码请求。
- 原生安全存储失败映射为专门的中文提示，明确系统密钥服务不可用、应用不要求设置车机密码。诊断只输出操作名称和异常类型，不输出 Cookie、token、二维码或异常堆栈中的敏感内容。
- 测试包此前共用 GitHub 正式发布检查，可能将用户引向不含本地修复的正式包。现在组合根根据实际包名将 `dev.bilisail.bilisail.test` 隔离：启动不请求正式版本、不记正式提醒状态，手动检查只说明通过同签名测试包覆盖升级。正式包的自动／手动更新行为不变，版本号不虚增。
- 本轮登录／更新定向测试 112 项通过，覆盖预检失败不发请求／不删除已有数据、取消与超时、正式与测试包身份隔离；`tool/check.ps1 -Stage Lint -SkipPub` 的全仓格式、分析和打包边界通过。没有将此前被环境问题阻塞的根全量测试算作本轮通过。

本轮仅解决应用侧诊断与更新通道问题，不修复该虚拟机的厂商 TA。没有改系统分区、系统应用、密钥库，没有清除应用数据，也没有以普通文件保存密钥和凭据作为回退；局域网设备的真实登录持久化仍未通过验收。

普通 x86_64 开发 Release 已重新构建并以同一签名覆盖安装到局域网用户 10，设备回读 SHA-256 为 `770183ad337ec0b9f5dfb2cae234666b36f8a4cfb8625671068e7bad5418dd32`，与本地产物一致；版本仍为 1.2.4+2 / 12402，非 debuggable，应用数据 inode 保持 9001。设备点击“获取登录二维码”后直接显示系统安全存储提示，日志为 `BiliSailCredentials: checkAvailability failed: ProviderException`，没有让用户再扫码。点击“检查更新”显示“当前为独立测试版，不接收正式版更新”，未弹正式版本升级窗口；启动及操作期间没有检出应用崩溃。脱敏 UI 文本分别保存在 `build/validation/e371-performance/lan-storage-precheck.txt`、`lan-update-channel.txt`，构建日志为 `lan-login-update-build.log`。
