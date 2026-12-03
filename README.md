# 潮汐

让音乐如潮汐般分明——一款跑在骁龙 NPU 上的本地人声分离工具。推理全在高通 HTP 上完成，不占 CPU、不联网、不上传数据。

App 自身可用，也可作为 SaltAudio 的分离后端被 Binder 调用（`SeparationService`，协议见 `ChaoxiContract`）。

## 功能

**人声分离**
- 单遍实时推理：分块推理完立即重建并写入输出，整首歌只推理一遍
- 输出两条音轨：人声分轨 + 伴奏残差（原音减人声，两轨相加即原曲）
- 常见音频格式均可输入（WAV/MP3/FLAC/M4A/AAC/OGG 等），自动重采样 44.1 kHz
- 峰值保护：输入超限自动缩放，输出限制 ±0.9 防削波

**输出格式**：WAV（PCM16）/ MP3（LAME）/ M4A（AAC-LC）/ Opus / FLAC（24-bit 无损）；
有损格式可选 64 / 96 / 128 / 192 / 256 / 320 kbps，选择会被记住

**实时试听**：推理期间可边跑边听已完成的部分，不用等整曲结束；播放不拖慢推理，落后就丢块

**自动适配手机**：按设备 SoC 自动匹配模型目标，无需手动对号入座

| 平台 | SoC | HTP |
|---|---|---|
| Snapdragon 8 Gen 1 / 8+ Gen 1 | SM8450 / SM8475 | v69 |
| Snapdragon 8 Gen 2 | SM8550 | v73 |
| Snapdragon 8 Gen 3 | SM8650 | v75 |
| Snapdragon 8 Elite | SM8750 | v79 |
| Snapdragon 8 Elite Gen 2 | SM8850 | v81 |

**安全**：APK 不含 QNN Runtime 和模型，均由用户本地导入并逐一校验 SHA-256；CPU 降级路径全部禁用，失败直接报错停止；完整运行日志可一键分享排障。

**对外接口**：`com.meng.audio.action.SEPARATE`（传入音频 URI，返回人声+伴奏两条 FileProvider URI）；也支持系统分享直接送音频进来。

## 使用

1. 导入手机 HTP 版本对应的 QNN Runtime ZIP
2. 导入该 SoC 的模型（裸 `.bin` 或模型 ZIP 包均可）
3. 选一首歌，开始推理；完成后可保存或分享

新增机型/模型只改 `app/src/main/assets/qnn_targets.xml`，不用动代码。native 库已预制在 `jniLibs/`，构建只需 JDK 17+ 和 Android SDK（`./gradlew :app:assembleDebug`），无需 NDK。