# Android Keystore 原生诊断

仅用于 Android 13+ 上已安装的 `dev.bilisail.bilisail.test`。探针通过同签名 instrumentation 在目标 UID 内独立验证 RSA 与 AES-GCM，不读取真实凭据，不依赖 Flutter，也不把口令降级存到普通文件。

默认单次运行只创建带随机 UUID 的 `bilisail.validation.*` 测试别名，并在 `finally` 中删除；输出仅含算法是否成功、异常类型和公开错误码。运行会结束测试版当前进程，随后应重新打开普通入口。不要指向正式应用。

在仓库根目录执行，先将 `ANDROID_HOME` 和 `JAVA_HOME` 指向本机现有 SDK/JDK（脚本不修改它们），替换设备参数。签名必须使用与测试版相同的既有 debug keystore：

```sh
DEVICE=192.168.31.160:15559
TOOLS="$ANDROID_HOME/build-tools/36.0.0"
OUT=build/validation/keystore-probe
mkdir -p "$OUT/classes" "$OUT/dex"
"$JAVA_HOME/bin/javac" -source 8 -target 8 \
  -bootclasspath "$ANDROID_HOME/platforms/android-36/android.jar" \
  -d "$OUT/classes" tool/validation/android_keystore_probe/KeystoreProbe.java
"$TOOLS/d8" --lib "$ANDROID_HOME/platforms/android-36/android.jar" \
  --output "$OUT/dex" "$OUT/classes/dev/bilisail/validation/keystore/KeystoreProbe.class"
"$TOOLS/aapt" package -f \
  -M tool/validation/android_keystore_probe/AndroidManifest.xml \
  -I "$ANDROID_HOME/platforms/android-36/android.jar" -F "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$TOOLS/apksigner" sign --ks "$HOME/.android/debug.keystore" \
  --ks-pass pass:android --key-pass pass:android --out "$OUT/probe.apk" "$OUT/aligned.apk"
adb -s "$DEVICE" install -r --user 10 "$OUT/probe.apk"
trap 'adb -s "$DEVICE" shell pm uninstall --user 10 dev.bilisail.validation.keystore' EXIT
adb -s "$DEVICE" shell am instrument -w --user 10 \
  dev.bilisail.validation.keystore/dev.bilisail.validation.keystore.KeystoreProbe
```

预期健康设备返回 `rsa=generated`、`aes=round-trip-passed`；instrumentation 退出码 0 只表示探针完成，必须读取两个算法结果。用户号应以设备实际当前用户为准。不能将虚拟车机上的厂商 TA 缺失推断为另一台真实车机上的故障原因。

需要验证跨进程时，保留已安装的探针包，生成随机 32 位十六进制 nonce，依次传入 `-e phase write -e nonce "$NONCE"`、结束测试包进程、`-e phase read -e nonce "$NONCE"`。必须在结束时使用相同 nonce 调用 `-e phase cleanup -e nonce "$NONCE"` 删除合成密钥与数据；输出中的 `aes=cross-process-passed` 和 `rsa=cross-process-passed` 才分别证明这两条测试路径成功。所有数据均为探针生成，不使用账号凭据。
