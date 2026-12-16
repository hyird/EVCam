# EVCam

EVCam 是面向吉利银河车机的四路行车记录仪。前台服务管理摄像头、合成预览、H.264 / H.265 分段录像、转向补盲、鱼眼校正、前台应用避让和屏幕休眠恢复。支持回放、截图、循环清理、开机启动、自定义按键和 Flyme Auto 状态栏控制。

**这是一次全新安装。** 包名和命名空间为 `io.github.hyird.evcam`，版本从 `1.0.0`（`versionCode = 1`）开始。新包不会覆盖旧包，也不迁移旧设置、授权、广播命令或回放索引。请先停止旧版录制和自启，以免争用摄像头。卸载旧版前先备份它的应用专属目录，Android 卸载时可能一并删除其中的录像。

## 使用

要求 Android 11（API 30）或更高版本、`arm64-v8a`、可用的 Camera2 输入和支持 Surface 输入的 AVC 或 HEVC 编码器。转向信号、车辆按键、系统小窗和状态栏插件依赖车机支持。首次运行授予相机权限；悬浮窗、使用情况访问、通知、存储等按实际使用的功能授权。

从主屏进入回放，点击设置。默认车型是银河 A7（带智驾）。至少一路有有效画面即可录制。单路断流后显示离线标记并独立重连；全部离线时结束当前分段，有画面后按录制意图恢复。

相机服务在亮屏启动、唤醒时立即巡检应用权限，亮屏期间固定每分钟检查一次，失败不退避。上一轮未完成时跳过本次。权限齐全时无需连接 ADB。缺少权限时使用本机已授权给 EVCam 的 ADB，普通 shell 即可尝试授权，不要求 root。电脑的无线 ADB 授权不能代替应用授权。

ADB 身份检查单独运行，启动和唤醒时立即检查，成功后每 5 分钟检查，失败后间隔延长到 10、20、30 分钟。熄屏或退出时两项任务都停止。

部分车机直接接受本机 ADB 连接（`CNXN`）。此时无需弹窗或密钥，巡检可读取 shell UID。设备要求认证（`AUTH`）时，巡检仅尝试已有密钥，不弹出新授权请求。后台补授权和请求 `adb root` 仍要求应用密钥通过认证。切换身份后会重连并复查 UID，期间可能中断无线调试并让 adbd 保持 root 身份。

巡检为当前 Android 用户的 EVCam 补齐相机、媒体、通知、所有文件访问、悬浮窗、使用情况访问、忽略电池优化和无障碍服务，补完后重新检查。手动关闭 EVCam 无障碍服务或移出电池优化白名单后，下一轮巡检会尝试恢复。日志读取及系统白名单由用户在权限页手动处理。

银河 E5（E245）的系统白名单配置和恢复需要 ADB shell 具有 root 权限。确认操作后，应用通过本机 ADB 执行 `id -u`。若 UID 非零，应用会尝试设置 `service.adb.root`，成功后请求重启 adbd。重连后若 UID 仍非零，再尝试一次 `adb root`。切换期间 ADB 连接会中断，调试服务可能保持 root 权限。固件是否允许切换取决于设备。无法确认 UID 为 `0` 时，应用会停止操作。

主预览铺满左侧操作栏以外的画面区域，不改变录像分辨率。点按左下角的分辨率和帧率标签可展开或收起录制详情；录制失败和恢复提示会自动显示。

点按 Flyme 状态栏图标展开录制卡片，在卡片内切换录制或点「打开主界面」进入实时画面。

| 车型 | 前 | 后 | 左 | 右 |
| --- | --- | --- | --- | --- |
| 银河 E5 | 2 | 1 | 3 | 0 |
| 26 款星舰 7 | 3 | 2 | 4 | 1 |
| 银河 A7（带智驾） | 2 | 1 | 3 | 0 |
| 自定义（初始值） | 0 | 1 | 2 | 3 |

星舰 7 仅枚举到四路且缺少 ID `4` 时，左侧使用设备枚举的首个 ID。自定义车型可以分别指定四个 ID。主预览和录像共用一组鱼眼参数，补盲使用独立参数，还可做缩放、平移、镜像和旋转校正。

### 录制控制与设置

- 手动开始或停止优先于本次行程的自动录制设置。熄屏会释放相机，泊车避让按配置暂停录制；亮屏或避让结束只恢复仍然需要的录制。手动退出会停止后台服务并阻止该次开机内自动拉起，直至手动重新打开。
- 鱼眼和补盲校正随画面更新；自动录制和避让策略立即重新判断。修改车型只重连映射发生变化的镜头，修改分辨率会先结束当前分段再重建媒体管线。分段时长和存储位置在下一分段生效。
- 「启动中」不等于已经写入录像。主屏只在有有效编码样本写入后显示「录制中」，并提示断流、存储降级、写入停滞和重试。

### 预览与录制画质

- 每路摄像头在当前输入分辨率下请求设备公布的最高可用帧率，同上限优先固定档。预览按实际到帧渲染，不等慢镜头，也不受录制定时器限制。开启录制不重配相机会话。
- **录制设置可选分辨率、视频编码和分段时长。** 所选尺寸同时用于每路相机输入和整幅四宫格录像。无法提供该尺寸的镜头显示离线。更改分辨率或编码会先保存当前片段。
- **视频编码默认为自动。** 手动选择 H.264 或 H.265 后只使用所选格式。默认优先使用单编码器连续编码；若单编码器在切段时未能生成合法 IDR，支持双实例的硬件编码器会自动切换为每 30 帧交替编码（实录 30 fps 时每组约 1 秒），由硬件在每组开头生成 IDR。双实例启动失败、组首缺少 IDR、两路输出不兼容或编码持续积压时，回退到单编码器或下一候选，并在应用进程重启前对相同格式和尺寸记忆该选择。所有候选都必须满足所选尺寸和最低目标码率。没有合适的编码器时会提示失败并重试。
- **帧率自动。** 编码或写盘跟不上时，只丢录制帧，不降分辨率、不补帧。MP4 保留采集时间差，回放不会加速。预览 FPS 统计合成面提交，「实录」统计实际写入的样本。两者可以不同，仍受曝光、共享 GPU 带宽、屏幕刷新率和温度影响。
- **码率自动。** H.264 和 H.265 都按旧版标准档计算。单路以 1280×720 的 4 Mbps 为基准，按像素数等比例调整，限制在 4–20 Mbps。四路合成上限为单路预算的 4 倍，受编码器上限约束。例如 1920×1536 的合成预算为 51.2 Mbps，使用最高支持 50 Mbps 的编码器时，目标在 16–50 Mbps 之间调整。双硬编交替写入同一条视频，两路使用相同目标。
- **目标与实写分开显示。** 持续积压或多次丢帧时降低目标，单次抖动不会立即降档。调节生效后至少等待 30 秒，写入持续平稳才逐步上调，无需切段。目标最低 16 Mbps，静止画面的 VBR 实写码率可能更低。编码器不支持运行时调节时保留上次接受的目标。

### 录像与存储

可以选择应用内部目录、U 盘或公共 DCIM。新录像写入所选位置的 `EVCam_Video/recordings/`，文件名如 `20250318_150407.mp4`，同秒重名时追加 `_001` 等序号。

录制前或切换到 U 盘前，应用会在目标目录试存一个临时文件，确认能完成最后的文件改名。U 盘未挂载、被拔出或写入失败时回退到应用目录。如果无法发布成片，同一目录暂停使用 10 分钟，避免每次切段都失败。后续检测通过后再尝试恢复遗留录像，正在录制的片段不搬移，下一分段才切回。

分段从关键帧开始，写入期间使用 `.recording` 后缀并保留恢复索引。切段后，新段可在上一段收尾时继续写入。只有封装结束、校验通过的录像才进入回放。停止录制后预览可继续工作，再次录制会等上次录像收尾完成。

服务启动或确认移动存储重新可写时检查中断的录像。录制期间暂停历史录像恢复，停录收尾后再检查尚未恢复的文件。只能抢救能验证的完整样本，掉电或拔盘前未落盘的画面无法保证恢复。回放不重命名或删除旧库，截图保存在应用图片目录的 `EVCam_Photo/`。

可在回放中锁定已保存的录像，解锁后才能删除。循环清理按设置的预留空间和下一段预计用量检查容量，只清理当前 `recordings/` 目录内最早的未锁定成片及对应缩略图，跳过刚发布的受保护分段。预留设为 `0` 会关闭循环清理，但仍检查能否写完下一段。

## 构建与安装

车机安装和运行 APK 不需要 JDK。命令行开发可在仓库根目录用 [mise.toml](mise.toml) 安装构建依赖。已有 Android SDK 时先设置 `ANDROID_HOME`，否则使用 mise 管理的 SDK。若 `local.properties` 中指定了 `sdk.dir`，请确保它指向同一目录。

```sh
mise trust
mise install
mise run deps
mise exec -- ./gradlew :app:assembleRelease
```

`mise install` 安装 Temurin 17、Android SDK 命令行工具、CMake 和 Ninja。`mise run deps` 按 Gradle 版本目录安装平台、Build Tools、NDK 和 Android 版 CMake，并安装 Platform Tools。首次安装请按提示阅读并确认 SDK 许可。

项目使用 Gradle Wrapper 9.8.1、Android Gradle Plugin 9.4.1 和 Kotlin 2.5.0，按 [Kotlin 官方兼容表](https://kotlinlang.org/docs/gradle-configure-project.html)选择工具版本。手动配置时需安装 Android SDK Platform 37.2、Build Tools 37.0.0、NDK `30.0.16248370` 和 CMake `4.1.2`。应用以 API 37.2 编译，目标 API 36。Android 模块共用的最低版本、编译工具和库版本见 [版本目录](gradle/libs.versions.toml)。

已配置 JDK 和 SDK 时可直接使用 Gradle Wrapper：

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease
```

Windows 使用 `gradlew.bat`。Release 产物为 `app/build/outputs/apk/release/app-release.apk`。仓库使用公开测试签名，不能作为生产发布的信任凭据。切换签名前应备份数据，同包名但不同签名的 APK 不能相互覆盖。

推送到 `V2` 或向 `V2` 提交拉取请求时，[构建 APK](https://github.com/hyird/EVCam/actions/workflows/apk.yml) 会自动运行，也可以在该页手动触发。登录 GitHub，打开成功的运行记录，在 **Artifacts** 下载 `EVCam-arm64-v8a.apk`。CI 仅提供测试签名的安装包，不创建正式发布。

应用从 [更新站](https://evcam.a-z.xin/update/latest.json) 检查更新，仅在 `versionCode` 高于已安装版本时提示。下载 `evcam-X.Y.Z.apk` 时显示进度，中断后再次下载会续传。安装前核对文件大小、SHA-256、包名、版本名、版本编码和签名。旧版客户端仍使用原更新源，首次切换需手动安装新版 APK。

选择“ADB 安装”时，车机需要已授权的本机 ADB 和可用的 `curl`。应用通过一次性本机连接把已下载的 APK 交给 ADB，在 `/data/local/tmp/` 复核大小和 SHA-256 后为当前用户覆盖安装，无需 root。车机缺少这些工具时，可选择“手动安装”。

正式发布不需要手改版本号。提交改动后，使用 Python 3.10+ 和 OpenSSH 运行 `python3 deploy/release.py --server 用户@evcam.a-z.xin --notes "更新说明"`（Windows 可用 `release.bat`），加 `--dry-run` 可只试构建。脚本比较本地与服务器版本，自动递增修订号和 `versionCode`，例如 `1.0.0 (1)` → `1.0.1 (2)`。确认后先上传并校验 APK，再原子替换 `latest.json`。成功后将回写的 `app/build.gradle.kts` 版本变更提交到仓库。普通构建、试构建和取消发布均不改版本。详细步骤见 [服务器发布](AGENTS.md#服务器发布)。

## 代码结构

| 模块 | 主要职责 |
| --- | --- |
| `:app` | Android 组件、UI、前台服务策略、Flyme 插件、权限和更新 |
| `:core:domain` | 纯 Kotlin/JVM 的服务命令、状态、车型映射、设置快照和回放数据 |
| `:core:platform` | 单一版本化设置存储、响应式状态流、日志、存储路径与并发限流 |
| `:core:vehicle` | 本机 VHAL gRPC 流订阅、纯 Kotlin Protobuf Wire 解码与信号状态折叠 |
| `:core:media` | 相机、零拷贝预览、自动帧率录制、回放索引、JNI 与 NDK C++ |

`CameraForegroundService` 创建 `CameraServiceRuntime`。主界面和补盲窗口通过各自的 Binder 接口与进程内 `StateFlow` 观察服务状态，显式控制命令由 `CameraCommand` 解码，设置更新经 `SettingsStore` 内存流驱动并防抖原子落盘。主线程处理策略和 UI，`PreviewLeaseManager` 管理补盲与鱼眼预览的抢占，主屏与副屏补盲矫正统一由原生 GL 执行。媒体控制按顺序执行，独立镜头的硬件操作和回放解码按可用核心数限制并发。车辆信号、系统查询和后台 I/O 使用共享协程调度器，不参与逐帧渲染。

```mermaid
flowchart LR
    A[Camera2 四路输入] --> B[AImageReader / AHardwareBuffer]
    B --> C[EVCamRender 零拷贝采集与预览]
    C --> D[主预览 / 补盲 / 副屏]
    C -->|共享 EGLImage 与采集时间戳| E[FrameHandoff / GPU Fence]
    E --> F[EVCamEncode 独立 EGL 合成与原生字形水印]
    F --> G[MediaCodec]
    G --> K[EVCamDrain 排空与排序]
    K -->|有界压缩样本队列| H[EVCamMux 分段封装和写盘]
    H --> I[已校验的 MP4]
    I --> J[回放索引和缩略图]
```

原生代码位于 `core/media/src/main/cpp/`。采集、渲染、录制与回放分别在 `camera/`、`render/`、`recording/`、`playback/`；共享的文件发布与存储规则在 `storage/`，诊断和 JNI 接口分别在 `diagnostics/`、`jni/`。`EVCamRender` 与 `EVCamEncode` 两个实时媒体线程不附着 JVM。开发和验证入口见 [AGENTS.md](AGENTS.md)。

## 排障

设置中的保存和上传日志均包含本次运行的相机、渲染、编码和存储诊断，不需要车机授予 Logcat 读取权限。遇到断流或录像缺失时，尽量在退出应用前手动上传，反馈日志编号和故障时间。若 U 盘上仍有 `.recording` 和 `.recording.idx` 文件，请保留两者，不要自行改名或删除。

```sh
adb shell dumpsys package io.github.hyird.evcam | grep versionName
adb shell dumpsys media.camera
adb logcat -v time -s CameraEngine CameraSlot CameraRecording EVCamMedia CameraService AndroidRuntime
```

排查录制卡顿时，比较同一镜头录制前、录制中和停录后的 `Input perf`。`sensorGapMaxUs` 是最大采集间隔，`held` 和 `peakHeld` 是当前和峰值持有的相机缓冲数。`readMaxUs`、`holdMaxUs` 分别从取得缓冲算到编码侧交回引用、缓冲交还系统。`encoderTailMaxUs` 是画面被替换后编码仍占用旧缓冲的最长时间。各项最大值不一定来自同一帧。

`Encode perf` 中，`readAsync` 表示通过原生围栏异步归还的帧数，此时交回引用不代表 GPU 已读完。`readSync` 表示同步等待的帧数。不支持原生围栏时按同步路径处理；导出失败时也会回退并计入 `exportFail`。比较 `exportMaxUs`、`fenceMaxUs` 和 `swapMaxUs` 可区分导出围栏、同步等待和编码面交换的耗时。

录制时，`Drain perf` 中的 `pollMaxUs` 包含等编码器输出的时间，`handoffMaxUs` 包含恢复校验值计算和等待队列空位的时间。`Mux perf` 的 `queuePeak` 显示积压条数和压缩数据量，`queueMaxUs` 是样本入队到开始处理的最长时间，`writeMaxUs` 包含切段、封装和索引操作。慢盘造成持续积压时，录制会在编码前跳过新画面，队列回落后恢复，不影响预览调度。停录日志中的 `Recording storage backpressure` 单独统计因此跳过的画面。

预览异常时，先对照相机 ID、输入尺寸、曝光帧率范围和实际到帧计数。录制失败时，检查是否有有效输入、编码器支持的分辨率、输出目录权限、剩余空间和锁定录像占用。补盲未出现时，检查转向灯属性、悬浮窗授权和前台避让策略。

## License

GPL-3.0，见 [LICENSE](LICENSE)。
