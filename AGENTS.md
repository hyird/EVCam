# EVCam 工程约定

默认用中文沟通、写文档；路径、命令、API 和协议字段保留原文。本文只写长期约束、决策依据与验证入口，不记工作日志。安装、车型预设和发布说明见 [README](README.md)。更新规则时并入对应主题，不在末尾追加另一套约定。

## 先找行为的所有者

从下表入口读一处真实调用，再看最低层行为测试。先查工作区现状，保留他人改动；不要靠回滚整个文件消除冲突。优先级：录像与数据安全、生命周期正确、长期可维护性、经测量的性能。

| 改动 | 首先看 | 验证边界 |
| --- | --- | --- |
| 启动、录制命令、屏幕和避让 | `CameraCommand`、`CameraServiceRuntime`、对应 `service/` 策略 | `CameraCommandTest`；实机测休眠、唤醒、手动停止与自动恢复交错 |
| 车型、鱼眼、补盲和存储设置 | `domain/settings`、`platform/settings/SettingsStore.kt`、`SettingsRuntimeCoordinator` | `PreferencesTest`；分别重置单镜头、单侧和整组 |
| 四路输入、主预览、补盲副屏 | `CameraEngine`、`CameraSlot`、`PreviewLeaseManager`、`cpp/render/` | `CaptureRateTest`、`renderer_geometry_test`；车机测 Surface 重建、横竖屏、主副屏同时显示 |
| 录制和分段 | `CameraRecordingController`、`cpp/render/`、`cpp/recording/` | `frame_handoff_test`、`segment_writer_test`；实机检查慢编码下预览、跨段首帧、末段可播放、低空间与拔盘 |
| 扫描、删除、缩略图和清理 | `media/playback`、`cpp/playback/` | `storage_test`；实机验证内部、公共目录和 USB |

## 模块与目录

- `:core:domain` 是纯 Kotlin/JVM。只放跨模块的值、约束和确定性规则；不得引入 Android、JNI、文件系统或设备时钟。输入边界拒绝非法命令，不用默认值把未知操作变成有效操作。
- `:core:platform` 依赖 domain，负责单一版本化设置存储、存储路径、日志和共享并发限流。配置快照、默认值与重置范围只有一处定义，不在配置层访问 Camera2 HAL。不要恢复已弃用的 `SharedPreferences`、索引或旧命令别名。
- `:core:vehicle` 依赖 domain 和 platform，负责车机本机 VHAL gRPC 流订阅与无状态 Protobuf Wire 解码，不引入闭源 native 解码库或进程级可变全局锁。
- `:core:media` 依赖 domain 和 platform，拥有相机、渲染、录制与回放。JNI 只在模块内使用；接口按 `camera`、`recording`、`playback` 和 `jni` 划分。C++ 实现放 `src/main/cpp/` 对应职责目录，共享头最小自包含，平台头优先留在实现文件。CMake 显式列出源文件，不用递归 glob。
- `:app` 是装配入口，负责 Android 组件、系统集成、服务策略和 UI。Activity 只负责视图与生命周期；UI 通过窄 Binder 接口或显式命令操作服务，不读写 native 句柄，不从日志文字推断录制状态。
- 同一业务只留一条路径。按依赖集、生命周期或可独立验证的职责拆分，不按行数拆分。不要引入代次前后缀、空转发类、全局可变注册表和只服务于假想扩展的工厂。移动接口时同步迁移调用方、测试、布局、混淆规则和构建清单，删除旧入口。外部协议规定的名称不属于可随意重命名的内部符号。

## 所有权和并发

1. 服务先装配再启动事件源。主线程串行处理策略和 UI；手动意图优先于自动设置，暂停不改写意图，有有效样本写入才算正在录制。延迟操作和订阅归所属生命周期的协程作用域管理，关闭先拒绝新命令、解绑生产者，再结束录制、关闭相机、回收渲染资源。旧回调不能作用于新会话。
2. `SurfaceView` 的 Surface 属于框架，调用者只解绑。自行创建的 `Surface`、`SurfaceTexture` 和 JNI 全局引用各有唯一释放者。帧回调先验证输入身份；撤销订阅不等于已排队回调退出。主预览使用独立合成面；补盲可抢占鱼眼预览，过期的 detach 不能释放新所有者的面。
3. 各相机按当前分辨率请求可用的最高帧率，同上限优先固定档。预览由真实到帧触发，不能由录制定时器驱动。录制帧率和目标码率自动调整；编码器的 `frame-rate` 仅为码控提示。保留采集时间差，不补帧、不追赶、不提供手动速率档位。
4. 逐帧链路只用三个 Native 所有者，其中 `EVCamRender` 与 `EVCamEncode` 全程不附着 JVM。`EVCamRender` 用原生 `ALooper` 独占 `AImageReader` / `AHardwareBuffer` 到帧、预览与主副屏统一 GL 矫正；`EVCamEncode` 用独立 EGL 上下文通过共享 `EGLImageKHR` 零拷贝采样原始帧、绘制预烘焙字形图集水印、等待 GPU 围栏并交换编码面；`EVCamMux` 排空编码输出、封装和写盘。硬件帧交接有界且经读围栏保护引用生命周期，不覆盖仍在读取的缓冲。拥塞时只丢录制帧，预览不等编码、磁盘或 GPU 围栏。停止先断开生产者、回收编码面，再发 EOS 并结束封装。
5. Kotlin 使用结构化协程与共享调度器，不为业务新建线程、线程池、`HandlerThread` 或非受控 `MainScope()`。控制协程串行拥有媒体句柄；独立相机查询和开关、缩略图解码按 `MediaParallelism` 限制并发，不固定 CPU 亲和性。进程内状态同步统一走响应式 `Flow` / `StateFlow`，不用静态 Activity `WeakReference`、轮询或同进程系统广播；高频设置内存合并防抖落盘，不吞掉卸载或租约变更；资源获取和取消竞争时仍须归还句柄。锁只保护交接状态，不持锁跨 JNI 回调、文件 I/O、EGL 交换或 join。
6. C++20 默认按值或 RAII 独占资源；非拥有参数使用引用或明确可空的指针。`JNIEnv*`、局部引用和借用的像素缓冲不得逃出有效期。系统调用失败立即保留原因；异常不得越过 C、JNI 或线程边界。媒体时间戳与超时用单调时钟，文件名和水印用墙钟。

## 录像与发布边界

- `.recording` 只用于写入。分段必须从同步帧开始；封装结束且校验成功后才发布为 MP4，重名不得覆盖。空间清理和回放索引以最终文件为准，不得把失败、未完成或零字节文件当作成功录像。
- 扫描不改名、不迁移、不清理。恢复与扫描分离，跳过正在写入的文件，只发布可验证的样本且保留已有锁定标记。只能在回放中锁定或解锁已完成的录像。循环清理按预留空间和下一段用量计算，只处理当前录像专用目录内可识别的已完成分段，排除锁定录像、受保护路径、符号链接、旧库和无关文件。删除缩略图以视频删除成功为前提。用户主动删除也必须验证目标属于当前扫描目录且未锁定。
- 断流只重连受影响的输入，有一路在线即可录制。相机输入与整幅录像都锁定所选尺寸，不裁边或降档；用户更改分辨率时先收尾再重建。编码器恢复只能切换同尺寸候选，无法满足 `RecordingBitrate` 下限的候选不得启用。
- 目标码率按实际写入帧率动态调整，与实写码率分开显示，不等待切段。路径和分段时长变更在下一同步帧切段时生效；正在写入的 U 盘移除时立即回退，不等待分段。不得把待切换路径显示为当前写入路径。
- Android 最低支持 Android 11（API 30）。应用和 Android 库从 `gradle/libs.versions.toml` 读取同一套 SDK、NDK 和依赖版本，不添加更低版本的兼容分支。升级编译工具不隐式改变 `targetSdk`。
- 应用身份和版本以 `app/build.gradle.kts` 为准。变更包名须同时处理组件、广播、授权、Provider、插件、原生入口、更新源和发行脚本。不得擅改厂商 AIDL 或 Flyme 宿主接口协议。禁止提交私钥、口令、机器路径和真实车机数据。
- 不因一次代码修改自动生成时间戳版本。正式发布递增 `versionCode`，`versionName` 用 `主.次.修订`。没有明确授权不运行发布脚本、不创建或推送标签、不改车机系统配置。

## 验证与交付

按改动选择最小覆盖范围。新增测试断言可观察的行为、错误和资源归还，不测试源码文本、转发次数或偶然默认值。跨模块变更从仓库根执行：

```sh
./gradlew :core:domain:test :core:platform:testDebugUnitTest :core:vehicle:testDebugUnitTest :core:media:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug
```

C++ 可移植逻辑使用主机测试，Android NDK 链接由 Gradle 负责：

```sh
cmake -S core/media/src/main/cpp -B build/native-tests -G Ninja
cmake --build build/native-tests
ctest --test-dir build/native-tests --output-on-failure --no-tests=error
```

连接支持 `arm64-v8a` 的 Android 11 或更高版本设备后，运行 `./gradlew :core:media:connectedDebugAndroidTest`，用合成输入验证预览、编码和 MP4 时间戳。涉及包名、JNI、反射或资源裁剪时还要构建 `:app:assembleRelease`，核对 APK 清单、ABI、JNI 导出和混淆后的入口。用 `mise exec` 复用已安装工具，临时产物放在忽略的 `build/` 下。分别报告通过的检查、未覆盖的车机行为和具体阻塞；构建通过不能代替实机预览、硬编和车辆信号验证。
