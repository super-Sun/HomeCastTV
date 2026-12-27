# HomeCast TV · 家庭投屏

HomeCast 是面向 Android TV 的 AirPlay 接收端，支持 iPhone 屏幕镜像以及微信直播、央视频等应用内的 AirPlay 视频直投。项目在 Sony KD-85X85K（国行 BRAVIA VH21、Android TV 12）上开发并进行真机测试。

## 功能

- **屏幕镜像**：H.264 / H.265 硬件解码，支持 1080p60、2K30/60、4K30/60 画质协商。
- **视频直投**：通过 Media3 ExoPlayer 播放手机发送的 HTTP(S) 视频地址，支持 HLS 多清晰度和自适应码率。
- **音画同步**：AAC-ELD / ALAC 软件解码、音频缓冲和视频呈现时钟。
- **实时流信息**：分辨率、编码、源帧率、输出帧率、视频码率、丢帧率及网络带宽估算。
- **独立直播**：开启后，手机退出直播页面，电视可以继续播放当前直播。
- **电视遥控器**：设备改名、镜像画质设置、播放流信息和清晰度选择。

实际画质及帧率取决于手机、视频片源、网络及电视硬件能力。直播切换时，手机应用需要发送新的视频地址。微信主动断开 AirPlay 后，需要重新投屏。

## 安装

从 [Releases](https://github.com/super-Sun/HomeCastTV/releases) 下载最新 APK，通过电视的 APK 安装器或 ADB 安装。首次侧载需在电视设置中允许相应安装方式。

```sh
adb connect TV_IP:5555
adb install -r HomeCastTV-v1.4.3.apk
adb shell am start -n com.homecast.tv/com.codelphi.airplay.MirrorActivity
```

网络 ADB 的设置方式因电视型号、系统版本而异。安装包支持 `armeabi-v7a` 和 `arm64-v8a`，最低 Android API 24。

## 使用

1. 打开电视上的 HomeCast，确保 iPhone 与电视处于同一局域网。
2. 屏幕镜像：打开 iPhone 控制中心，选择「屏幕镜像」中的 HomeCast 设备。
3. 视频直投：在支持 AirPlay 的手机应用中选择 HomeCast。
4. 播放时按遥控器 OK 键查看流信息、选择清晰度或调整独立直播模式。开启独立直播后，可在电视面板中主动停止投屏。

## 从源码构建

- JDK 17
- Android SDK Platform 34
- Android NDK 26.1.10909125
- CMake 3.22.1
- Gradle 8.7（使用仓库中的 Gradle Wrapper）

配置 Android SDK 路径，例如设置 `ANDROID_HOME`，然后运行：

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

macOS 也可以使用 `./build-local.sh`。生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

仓库包含两个 ABI 的原生依赖和对应源码。需要重建依赖时，可使用 `deps/build_openssl.sh`（分别传入 `armeabi-v7a`、`arm64-v8a`）及 `deps/build_ffmpeg.sh`。

进一步的开发、真机测试和版本记录见 [HOMECAST.md](HOMECAST.md)。

## 开源许可与致谢

本项目基于 [gzhanlei/uxplay-android](https://github.com/gzhanlei/uxplay-android) 与 [UxPlay](https://github.com/FDH2/UxPlay) 开发，保留原始版权声明及 [GPL-3.0 许可](LICENSE)。感谢 Lei Han（gzhanlei）、Bourne Young（young40）以及 UxPlay 和其他依赖项目的贡献者。原始提交历史可在对应的上游仓库查看，上游项目说明见 [UPSTREAM_README.md](UPSTREAM_README.md)。

第三方组件的许可证和对应源代码保留于 `uxplay/`、`deps/libplist/`、`deps/openssl-source/` 和 `deps/ffmpeg-source/`。Media3 通过 Gradle 依赖引入。

HomeCast 是独立开源项目，与 Apple、Sony 或其他应用提供商无隶属关系。
