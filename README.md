# 潮汐：外部 QNN HTP 音频分离基准（v0.6.1，公共双轨输出）

这是独立 Android 隔离基准 App，仅修改本目录；正式音频分离 App 未修改。应用名为“潮汐”，应用 ID 为 `com.meng.audio`，versionCode `14` / versionName `0.6.1`，可覆盖安装 v0.6.0，只构建 `arm64-v8a`。目标从 Snapdragon 8 Gen 1 (SM8450) 起，按设备 SoC 自动匹配；支持的 HTP 版本为 v69/v73/v75/v79/v81。

## 当前输出行为

每次成功任务会输出两份文件：所选模型的人声目标轨，以及用同一采样率、同一输入缩放后的原音减去人声得到的伴奏残差轨。两轨都按 WAV、MP3 或 FLAC 设置编码，并写入公共 `Download/AudioRuntimeBenchmark/`。Android 10+ 通过 MediaStore 发布；Android 9 及以下在用户授权后写入公共下载目录。完成校验后清理本次应用缓存中的编码副本，不再额外保存 `_Original.mp3` 等原音文件。

推理采用单遍实时分块处理：QNN 每完成一个分块，应用就进行 overlap-add，把人声 PCM 块写入人声编码器，同时逐帧读取重采样输入并计算“输入 − 人声”，写入伴奏残差编码器；不会保存持久目标 PCM、频谱缓存，也不会二次推理。可选试听仍只播放人声。解码、重采样和待发布编码文件仅在应用缓存目录临时存在，任务结束时清理。

为了避免单遍写出时削波，人声与伴奏残差样本在流式写入前限制在 ±0.9。输入峰值超过 0.9 时，模型输入和残差计算会先按峰值缩放到 0.9；该实时路径不再进行整曲回读的二次峰值归一化。

输出格式设置同时影响两条分轨：WAV 为 PCM16；MP3 使用 LAME，提供 128、192、256、320 kbps CBR；FLAC 由 libFLAC 编码为 24-bit。默认 MP3、320 kbps。因此，原先看到的 `_Original.mp3` 是逐字节保留输入格式的原音副本（当时输入音频本来就是 MP3），不是推理缓存；新版本不再生成原音副本，两条成品都使用当前所选输出格式。

## QNN 与模型边界

Java 导入器从系统文件选择器读取 Runtime ZIP 与模型文件，固定检查 SHA-256 后分别复制到应用私有目录 `files/qnn-runtime/htp-v<arch>/` 和 `files/models/<profile>/`。应用自己的 JNI 从这些目录加载 QNN HTP/System 库，并通过 QNN C API 校验、恢复 Context Binary。目标条目（HTP 版本、四个 .so 的 SHA-256、各 SoC 的 Context Binary 文件名与哈希）由 `assets/qnn_targets.xml` 灵活定义，不再写死 SM8550 / HTP v73。

QNN 初始化、metadata 校验或推理失败时任务立即停止。CPU EP、CPU session 和 CPU fallback 均关闭；不会创建 ONNX Runtime session。只有 HTP `graphExecute` 返回 `QNN_SUCCESS` 才记作 QNN 调用成功，这不单独证明硬件利用率或音质等价。

### 灵活目标（qnn_targets.xml）

`app/src/main/assets/qnn_targets.xml` 定义：

- `<runtime htpArch="...">`：该 HTP 版本的 4 个运行库文件名与 SHA-256。
- `<profile ...>`：模型 profile（id、displayName、graphName、几何参数、visible）。
- `<variant socModel="..." htpArch="..." contextBinary="..." contextSha256="...">`：每个 SoC 的 Context Binary。

设备 SoC 通过 `Build.SOC_MODEL`（API 31+）匹配 `<variant socModel>`。当前内置目标（自 Snapdragon 8 Gen 1 起）：

| SoC | socModel | HTP | 平台 |
|---|---|---|---|
| SM8450 | 36 | v69 | Snapdragon 8 Gen 1 |
| SM8475 | 42 | v69 | Snapdragon 8+ Gen 1 |
| SM8550 | 43 | v73 | Snapdragon 8 Gen 2 |
| SM8650 | 57 | v75 | Snapdragon 8 Gen 3 |
| SM8750 | 69 | v79 | Snapdragon 8 Elite |
| SM8850 | 87 | v81 | Snapdragon 8 Elite Gen 2 |

### QNN Runtime

每个 HTP 版本的 ZIP 根目录必须直接包含以下四个文件；文件名与哈希固定（见 `assets/qnn_targets.xml`）。导入时会校验 SHA-256，并将运行库文件设为只读。以 HTP v73 为例：

| 文件 | SHA-256 |
|---|---|
| `libQnnHtp.so` | `10cefeda0429dd2ebe022d1b7e026ca6b04c2e7245c14d292b1ac93bc2a49a4b` |
| `libQnnSystem.so` | `dfad964db348edb8c2f1b5c663029e8a4b3220fe547742de7429a9c172f8c3fd` |
| `libQnnHtpV73Stub.so` | `0a670eb1aa05a60b2a0449c5af873723b7879337712f9d253691f8ecfa021134` |
| `libQnnHtpV73Skel.so` | `3c35288c0179311ae943ef9b65c1f166d973937450077925dc789afb43e8a41f` |

v69/v75/v79/v81 的 Stub/Skel 文件名与哈希同样在 XML 中定义。不需要 `libQnnHtpPrepare.so`；Prepare、其他架构库均不接受。

### Context Binary

在模型 profile 中选择目标（默认按设备 SoC 自动匹配），再导入对应模型文件。UVR MDX-Net 3 (9662) 的 Context Binary 按 SoC 变体提供（`.bin`，或含 `.bin` 的模型 ZIP）：

| SoC 变体 | Context Binary 文件名 | Context Binary SHA-256 |
|---|---|---|
| SM8450 (v69) | `UVR_MDXNET_3_9662_sm8450_htp.bin.SM8450.bin` | `4912c1378559c0a7dc251a7e9c3cb41a66edc6f55bf540c4a5351edb7550a67c` |
| SM8475 (v69) | `UVR_MDXNET_3_9662_sm8475_htp.bin.SM8475.bin` | `f40114c846f71c9ede1eac04616a1a8055516ce63e75284cdd6504eddd51b710` |
| SM8550 (v73) | `UVR_MDXNET_3_9662_sm8550_htp.bin.SM8550.bin` | `3f5c4dde6684e5da69fbfe79d6fd8b71833fadf86368e877e3760c0985f73c92` |
| SM8650 (v75) | `UVR_MDXNET_3_9662_sm8650_htp.bin.SM8650.bin` | `de42225ff6e31882d47df8097197ed2826f9053dff7d9caa1fb9d22fd5288193` |
| SM8750 (v79) | `UVR_MDXNET_3_9662_sm8750_htp.bin.SM8750.bin` | `352c50f336633a19e28c2c3bcf7cd0e15f73202738535c7109bbd4f289390c57` |
| SM8850 (v81) | `UVR_MDXNET_3_9662_sm8850_htp.bin.SM8850.bin` | `0f09e56dcef0dd226bb66257742bae620916d25372fd62d80a5d1a5fcd5a39ee` |

Kim Vocal 2 保留在 XML 中但标记 `visible="false"`（暂隐藏），其 SM8550 变体可日后启用。

## 保存、分享与 Intent

“保存最近音频”、系统分享和 `EXTRA_OUTPUT_URIS` 只包含人声轨与伴奏残差轨，顺序固定为人声、伴奏；文件已在公共 Download 目录中。没有频谱缓存导出入口。

`SaltAudioContract` 公开 `com.meng.audio.action.SEPARATE`。调用方通过 `EXTRA_INPUT_URI` 或 Intent data 提供音频 `content://` URI，并授予读权限；应使用 Activity Result 方式启动。每个请求都要求所选外部模型与 QNN Runtime 就绪，之后执行实际 HTP 推理（目标 SoC 对应的 HTP 版本）；成功时返回两条公共 Download 内容 URI（Android 9 及以下为 FileProvider URI），失败原因通过 `EXTRA_ERROR` 返回。标准 `ACTION_SEND` 也支持把音频交给 App 手动运行。

## 编码器和构建

MP3 使用 LAME 4.0（[官方项目](https://lame.sourceforge.io/)）；FLAC 使用 libFLAC 1.5.0（[Xiph 官方发布](https://downloads.xiph.org/releases/flac/flac-1.5.0.tar.xz)）。源码包包含两套上游源码及许可证文件，Android 配置说明位于 `app/src/main/cpp/third_party/README-ANDROID-CODECS.md`。App 只启用所需编码库，不启用工具、测试程序或推理 fallback。

完整源码包：`deliverables/runtime-benchmark-sm8550-qnn-only-external-v0.5.3-source.zip`。源码包包含 Gradle wrapper、Java/JNI/C++ 工程源码、QNN 公共头文件、LAME 4.0、libFLAC 1.5.0 和许可证；不含 APK build 输出、本机 `local.properties`、QAIRT SDK、外部模型二进制或 QNN SDK Runtime。未打包 `app/src/legacy` 旧 CPU fallback 源码及模型。

构建环境：Java 17+、Android SDK Platform 35、Build Tools 35.0.0、NDK 28.0.13004108、CMake 3.22.1。配置 SDK 后在源码根目录运行：

```bash
./gradlew :app:assembleDebug
```

## v0.6.1：人声与伴奏残差写入公共 Download

- 同一遍 QNN 实时推理流式写出人声；逐帧计算“经过相同缩放的 44.1 kHz 原音 − 人声”，写出伴奏残差，不额外保存原音副本。
- 两条成品都采用当前 WAV/MP3/FLAC 设置，写入 `Download/AudioRuntimeBenchmark/`；Android 10+ 使用 MediaStore，并在校验完成后提交可见文件。
- 成品确认写入公共 Download 后清理本次临时编码文件；既有 v0.6.0 私有输出不迁移、不自动删除。API 27–28 需运行时授权写入公共 Download。
- 版本递增到 versionCode `14` / versionName `0.6.1`，可覆盖安装 v0.6.0；保留 QNN-only、无 CPU fallback、SoC/HTP 自动匹配与现有编码格式选择。
- 本次为离线构建；未连接 PJE110/SM8550 真机，尚未验证实际 HTP 执行、音质、系统 Download 展示及安装覆盖行为。

## v0.6.0：灵活目标加载（XML）

- 新增 `assets/qnn_targets.xml`，用 XML 定义 HTP Runtime（v69/v73/v75/v79/v81）与各 SoC 的 Context Binary，取代写死的 SM8550 / HTP v73。
- 设备侧通过 `Build.SOC_MODEL`（API 31+）自动匹配目标，从 Snapdragon 8 Gen 1 (SM8450) 起。
- 运行库与模型目录按 HTP 版本/profile 隔离（`files/qnn-runtime/htp-v<arch>/`、`files/models/<profile>/`）。
- Kim Vocal 2 标记 `visible="false"` 暂隐藏；UVR MDX-Net 3 (9662) 提供 6 个 SoC 变体。
- JNI `nativeCreate` 增加 htpArch / expectedSocModel 参数；Context Binary socModel 校验按目标动态化。
- 本次构建应验证 versionCode `13` / versionName `0.6.0`、唯一 ABI `arm64-v8a`、APK v2 签名、zipalign、无 QNN SDK Runtime/模型资产，以及 MP3/WAV/FLAC 编码器仍参与构建。
- 当前环境没有连接真机（SM8450/SM8475/SM8550/SM8650/SM8750/SM8850）；离线构建和静态检查不能替代手机端 HTP graphExecute、实时试听、端到端音质或稳定性验证。

## v0.5.3：实时分块推理

- 移除持久目标 PCM/频谱缓存的创建、校验、迁移、复用与导出逻辑；每次任务都执行 QNN HTP 推理（当时仅 SM8550/HTP v73）。
- overlap-add 完成的目标 PCM 分块直接流式写入 WAV、MP3 或 FLAC 编码器；原音副本仍逐字节保留，不生成伴奏残差。
- 可选 AudioTrack 试听改为在推理期间实时播放已完成的分块；QNN、CPU fallback、目标 SoC/HTP、格式与码率限制保持一致。
- v0.5.2 的旧缓存文件（若设备上已有）不会被新版本读取、复用或导出；本次不自动删除设备已有私有数据。
- 本次构建应验证 versionCode `12` / versionName `0.5.3`、唯一 ABI `arm64-v8a`、APK v2 签名、zipalign、无 QNN SDK Runtime/模型资产，以及 MP3/WAV/FLAC 编码器仍参与构建。
- 当前环境没有连接 PJE110/SM8550 真机；离线构建和静态检查不能替代手机端 HTP graphExecute、实时试听、端到端音质或稳定性验证。

## 历史版本

v0.5.2 曾加入持久缓存与免推理复用；该功能已由 v0.5.3 的单遍实时分块推理取代。旧版 APK 与源码 ZIP 作为历史交付物保留在 `deliverables/`。

v0.5.1 更新了海浪 launcher 图标。v0.5.0 引入 saltaudio Intent API、保存/分享双轨结果和初版流式试听；正式分离 App 在这些版本中均未修改。
