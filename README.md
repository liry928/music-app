# 音乐

Android 本地音乐播放器（MVP），纯本地播放，无联网上传。

## 功能

- SAF 自选一个音频目录，自动递归扫描 `.m4a/.mp3/.flac/.wav/.ogg/.aac/.opus` 等音频；文件名按数字大小自然排序（`p1 → p2 → p9 → p10 → p22 → p100 → p142`）
- 后台播放：`MediaPlayer` + 前台服务 + `MediaSession`，通知栏显示歌名与播放/暂停/上一首/下一首，支持耳机与蓝牙媒体键；切歌时 `reset/setDataSource` 在独立后台线程执行，不阻塞界面绘制
- 播放模式：顺序播放、单曲循环、随机播放
- 歌单：新建 / 改名 / 删除，歌单内可加歌、删歌、批量添加；歌曲用稳定的内部编号存储，文件夹/文件改名或移动后重新扫描会自动认回原歌曲，找不到的歌在歌单里保留、标为失效，可手动「清理失效歌曲」
- 点歌即播：在「全部歌曲」或任意歌单点一首歌，该列表整体成为播放列表，按当前模式播放
- 下一首播放：给歌曲选「下一首播放」就是把它插入当前播放列表，位置在当前播放（或最近播放）那首之后，不打断正在播放的音乐；连续多选按选择顺序依次插入；插进来的歌就是播放列表的一员，播完不会消失；随机模式下会先按插入顺序连播这一段，再恢复随机
- 播放列表：显示始终保持原顺序，随机只在播完时挑下一首；可移除单曲、清空；「下一首播放」插入的歌曲显示在对应位置
- 播放状态由服务持久化，重开 App 可恢复队列、模式与进度
- 单页酷狗风格主页：顶部个人区，「所有歌单」（全部歌曲置顶 + 自建歌单），底部「个人主页」（检查更新 / 音频目录 / 刷新目录 / 关于），底部迷你播放条；全部歌曲、歌单、播放列表为二级页
- 歌曲操作面板：浅灰底、深色图标文字，含下一首播放 / 添加到歌单 / 移除 / 批量选择，取消在最后一行
- 歌单详情页：顶部大封面（点封面或右下角 ⓘ 从本地选图替换，可给「全部歌曲」也设封面，三张卡片层叠效果）、歌单名、来自（主页可改的昵称）、分享/下载；工具行有播放按钮（常驻三角形，点了就播：当前歌在本列表就继续/开始播放，否则从本列表第一首可用歌曲播起；批量/搜索时隐藏）、曲目数、搜索、排序（下一步再定）、批量操作；导航栏右上角 ⋯ 是歌单菜单（播放全部/批量/重命名/删除，仅歌单页有）；歌曲行显示序号/正在播放动效与歌手名（读标签，后台异步补全）；底部悬浮小封面可点开歌曲详情页，右下角定位当前歌曲
- 批量操作（针对当前所在列表）：工具行左侧「全选（已选 N 首）」、右侧「完成」，进入批量不改变列表位置；底部「下一首播放 / 添加 / 删除」；全部歌曲 / 喜欢 / 自建歌单都可批量选歌，全部歌曲不能删除歌曲，「喜欢」歌单不能改名/删除
- 搜索：工具行内联切换，按歌曲名或歌手名实时过滤
- 封面左右滑动：静止只显示当前封面盖住底座（底座固定不动）；拖动超过 28px 才出现相邻封面（中心距 390，空隙 140）；左滑下一首 / 右滑上一首；慢拖到 220px 或松手速度≥0.5px/ms（位移≥20px）切歌，松手后从当前拖动位置直接缓出滑到目标（不回弹、不重新起跑，时长按剩余距离缩放），未达阈值则从当前位置缓出收回；同一歌手的两张封面按歌曲顺序交替，相邻封面是目标歌手的图；切歌时相邻封面滑入中心，覆盖底座
- 音乐详情页：点底部迷你播放条歌名区自下而上滑入，左上角下拉箭头滑出；显示歌名（过长时左右渐隐单向循环滚动，歌单行不滚动）/歌手（读音频标签，取不到显示「未知歌手」）、封面优先用歌曲自带的图（m4a 内嵌封面），没有时按歌手取封面（每个歌手两张，按歌曲顺序交替；更多 → 歌手封面可自行设置，不再预置 warma），再没有用内置默认封面、封面旋转动画、歌词占位（无歌词隐藏）、分享、喜欢、更多（歌手封面 / 关于）、进度条与上一首/播放/下一首，左下播放模式，右下播放列表面板（单一「播放列表」+ 来源歌单名）
- 列表定位：进入全部歌曲/歌单或打开播放列表时，自动把正在播放的那首滚到中间附近（只定位一次，切歌不跟随）
- 播放统计埋点：后台服务按实际播放时长累计，累计达该曲时长 40% 记一次播放，存入 `play_stats`（`{sid: {毫秒, 次数}}`，按稳定歌曲编号记，改名不丢）；个人主页显示「听歌时长」（全部歌曲累计毫秒折算，向下取整到分钟，如 4893 分钟）
- 本地日志：更新检查/下载/安装、播放错误、目录扫描、JS 报错写入本地日志；「个人主页 → 日志」可查看、复制、分享、清空
- 喜欢：内置「喜欢」歌单（固定紧跟「全部歌曲」），详情页红心即加入/移除
- 检查更新：GitHub Release（API 优先，403 限流时回退 `releases.atom`）；下载直连失败自动切换 gh-proxy 备用通道，校验文件大小与 sha256 后安装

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

版本对照：1.0 = versionCode 1，1.1 = versionCode 2，1.2 = versionCode 3，1.3 = versionCode 4，1.4 = versionCode 5，1.4.1 = versionCode 6，1.4.2 = versionCode 7，1.4.3 = versionCode 8，1.4.4 = versionCode 9，1.4.5 = versionCode 10，1.4.6 = versionCode 11，1.4.7 = versionCode 12，1.4.8 = versionCode 13，1.4.9 = versionCode 14，1.5.0 = versionCode 15，1.5.1 = versionCode 16，1.5.2 = versionCode 17，1.6.0 = versionCode 18，1.6.1 = versionCode 19，1.6.2 = versionCode 20，1.6.3 = versionCode 21，1.6.4 = versionCode 22，1.6.5 = versionCode 23，1.6.6 = versionCode 24。

## 下载

<https://github.com/liry928/music-app/releases/latest>

## License

MIT（见 [LICENSE](LICENSE)）
