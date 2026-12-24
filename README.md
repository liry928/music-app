# 音乐

Android 本地音乐播放器（MVP），纯本地播放，无联网上传。

## 功能

- SAF 自选一个音频目录，自动递归扫描 `.m4a/.mp3/.flac/.wav/.ogg/.aac/.opus` 等音频，按文件名排序；可点「刷新目录」
- 后台播放：`MediaPlayer` + 前台服务 + `MediaSession`，通知栏显示歌名与播放/暂停/上一首/下一首，支持耳机与蓝牙媒体键
- 播放模式：顺序播放、单曲循环、随机播放
- 播放列表：从「全部歌曲」点 ＋ 加入，在「播放列表」点 － 移除；列表、模式、上次播放位置和进度均持久化
- 检查更新：GitHub Release（API 优先，403 限流时回退 `releases.atom`）

## 构建

手工工具链，不依赖 Gradle：

1. 将 `apk/res`、`apk/src`、`apk/assets`、`apk/AndroidManifest.xml` 复制到纯 ASCII 临时目录（`aapt2` 不支持中文路径）
2. `aapt2 compile --dir res -o res.zip`
3. `aapt2 link -o base.apk -I <android.jar> --manifest AndroidManifest.xml -A assets res.zip --java gen --min-sdk-version 26 --target-sdk-version 33`
4. `javac -source 8 -target 8 -bootclasspath <android.jar> -d classes gen/com/liry/music/R.java src/com/liry/music/*.java`
5. `jar cf classes.jar -C classes .` → `d8 --release --min-api 26 --lib <android.jar> --output dex classes.jar`
6. 把 `classes.dex` 注入 `base.apk` → `zipalign -f 4`
7. `powershell -ExecutionPolicy Bypass -File apk/tools/sign.ps1 -Unsigned <unsigned.apk> -Out music.apk`

签名密钥固定为 `apk/tools/signing/music-sign.jks`（不入库，不要删除），口令由 `MUSIC_KS_PASS` 或 `apk/tools/signing/password.txt` 提供。

## 版本规则

- 新功能：升 minor（`1.0 → 1.1`）
- 优化 / 修 bug：升 patch（`1.0 → 1.0.1`）

版本对照：1.0 = versionCode 1，1.1 = versionCode 2。

## 下载

<https://github.com/liry928/music-app/releases/latest>

## License

MIT（见 [LICENSE](LICENSE)）
