# mg4shell

手机端的 adb 客户端，用来远程操作 MG4 车机（德赛西威 8155 / Android 11 AAOS）。

adb 协议是纯 Java 自己实现的，手机上不需要装 adb、Termux 或任何二进制文件。
没有 Gradle、没有第三方依赖，一个 `build.sh` 直接编译出 APK。

## 下载

- GitHub：https://github.com/kicer/mg4-adb-shell/releases
- Gitea：https://git.foresh.com/kicer/mg4-adb-shell/releases

debug 签名，`adb install -r mg4shell.apk` 或直接在手机上点安装。

## 前提

车机要有 adb 通道。无线 ADB 怎么开见 [esp32-mg4](https://github.com/kicer/esp32-mg4)，
那套方案插上开发板就能连，不需要 USB 线。装好本 app 之后，操作车机全程在手机上完成。

车机和手机连同一个热点即可。

## 界面

顶部一条连接栏，填 `<车机IP>:5555`，点「连接」。
下面三个 tab：**shell** / **文件** / **批量**。

### shell

| 输入 | 去哪执行 |
|---|---|
| `adb shell ls /sdcard` | 车机 |
| `ls /sdcard` | 手机本地 |
| `adb push /sdcard/a.txt /sdcard/b.txt` | 手机 → 车机 |
| `adb pull /sdcard/log.txt` | 车机 → 手机 Download |
| `adb devices` | 显示当前连接 |
| `$wget <url> <保存路径>` | 手机下载文件 |

- `adb shell "..."` 外层双引号会自动剥掉
- `adb push` 直接写本地路径，不弹选择器；本地文件不存在会直接报错
- 支持多行粘贴，一次跑一批
- `#` 开头的行当作注释跳过

输出分色：命令回显深灰，`[错误]` 红、`[通过]` 绿、`[已停止]` 橙。

### 文件

车机文件浏览，点文件夹进、点 `..` 或面包屑返回。

长按文件：下载 / 重命名 / 删除 / 复制路径。
右上角 `+` 把手机上的文件传到当前目录。

### 批量

把一串命令存成一组，一次性跑完。

- 右上角 `+` 新建：填组名，下面每行一条命令
- 点卡片编辑，长按卡片选 执行 / 编辑 / 删除 / 复制全部命令
- 执行时输入框锁住、发送按钮变红色「停止」，点了立即中断（直接关掉 adb 连接）
- 编辑框左边有行号，只按真正的换行编号，长命令自动折行不占号

预置了一条 **ovdash hud**，是 [mg4-dashboard](https://github.com/kicer/mg4-dashboard)
的完整安装流程：下载 → 推车机 → 装 → 等装完 → 授权 → 启无障碍 → 打开。

命令不写死在代码里，在 `assets/preset.txt`：

```
# 注释行会被跳过

[组名]
每行一条命令
$wget https://example.com/x.apk /sdcard/Download/x.apk
```

加新组就再写一个 `[组名]`。改完 `./build.sh` 重新编译就行，不用动 Java。

`preset.txt` 会原样打进 APK 的 `assets/`，**注释也一起保留**。装完想确认预置内容，
`unzip -p mg4shell.apk assets/preset.txt` 就能看到带说明的完整文本。

## 编译

需要 JDK 17、Android SDK（`build-tools;35.0.0` + `platforms;android-34`）。

```bash
./build.sh
```

产物在 `build/aligned.apk`，同时拷一份到根目录 `mg4shell.apk`。

脚本会优先用 `JAVA_HOME` / `ANDROID_HOME`，没设的话走 macOS 上 Android Studio 的默认路径。

签名用 `$HOME/.android/debug.keystore`，口令 `android`。找不到的话自己生成一个：

```bash
keytool -genkeypair -keystore ~/.android/debug.keystore -storepass android \
  -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Android Debug,O=Android,C=US"
```

## 包信息

- 包名 `com.kicer.adbshell`
- minSdk 21 / targetSdk 30
- debug 签名，可直接覆盖安装

## CI

GitHub Actions（`.github/workflows/build.yml`）：

- 推 `master` / 提 PR：编译 + 校验 + 上传 artifact
- 打 `v*` tag：额外创建或更新 Release，把 `mg4shell.apk` 传上去

Gitea 通过 push mirror 把 `master` 和 tag 同步到 GitHub，编译在 GitHub 那边做。
如果配了 secret `ANDROID_KEYSTORE_BASE64` 就用它签名，否则每次跑都会生成临时 key
（那样发出来的 APK 和历史的签名对不上，覆盖安装会失败）。

## 相关

- [esp32-mg4](https://github.com/kicer/esp32-mg4) — 无线 ADB 硬件方案
- [mg4-dashboard](https://github.com/kicer/mg4-dashboard) — 车机数据 HUD，本项目的预置脚本装的就是它
