# SPW AI Automix · 智能衔接

为 [Salt Player for Windows](https://store.steampowered.com/app/3009140/) 开发的非官方实验插件。它在本机分析当前歌曲的结尾和下一首的开头，寻找合适的交接点，让两首歌在播放器原有队列中自然过渡。

**0.8.5** 专注于两首歌之间的衔接。下一首仍由播放器和用户的队列决定。本版已通过构建和安装包检查，尚未完成播放器内的完整试听验证。开发环境为 Windows x64、Salt Player 1.20.0 Steam 版。

## 安装和使用

1. 在仓库的 **Releases** 页面下载 v0.8.5 的 `.spmod` 文件（约 572 MiB，含模型和推理库）。GitHub 自动生成的 Source code 压缩包供开发使用。
2. 在 Salt Player 的 **设置 → 创意工坊** 中使用本地插件安装功能，选择安装包并启用「AI 智能衔接原型」。更新时沿用同一个插件 ID。
3. 在插件设置里打开「自动分析」「提前分析下一首」和「双轨智能衔接」。建议关闭其他交叉淡化效果，避免重复处理音量。
4. 选择推理设备。默认“仅 GPU”需要 NVIDIA CUDA 12 和 cuDNN 9。可把相关 DLL 所在目录设为环境变量 `SPW_AI_CUDA_LIB_DIR` 后重启播放器。也可选择“GPU 优先，失败时用 CPU”或“仅 CPU”。仅 GPU 模式失败时不会自动回退。
5. 连续播放两首本地歌曲。开启歌名旁状态点后，绿点表示混音通道已准备，红点表示尚未就绪。绿点不代表已经完成交接。

## 已实现的功能

| 环节 | 0.8.5 的行为 |
| --- | --- |
| 识别下一首 | 通过 Workshop API 获取当前曲目，通过版本相关的反射代码读取普通或随机队列快照 |
| 节拍分析 | 当前曲尾、下一首曲头各取最多 36 秒，转为 22.05 kHz 单声道和 128 维 log-mel 特征，运行三个 Beat This! Final 模型 |
| 选点 | 优先参考至少两个模型共同识别的小节第一拍，结合普通节拍、曲尾衰减和下一首起音，节拍稀疏时使用时间估计 |
| 混音 | 前后各准备最多 30 秒的混音素材，按选定长度截取。使用正弦和余弦增益交叉淡化，实际重叠时长随歌曲变化 |
| 播放交接 | 预渲染双轨片段，尝试预定位下一首，拖动进度后重新定位并复用分析结果 |
| 本地缓存 | 按路径、大小、修改时间、分析窗口版本和首尾方向区分缓存 |

节拍模型只负责预测节拍和小节第一拍。选点、淡化、通道定位与交接由插件代码完成。当前未实现人声分离、自动变速或调性匹配。

## 为什么移除了智能排序

早期版本做过三步实验。问题出在如何让播放器稳定使用排序结果。

1. **计算顺序可行。** 原型提取曲首与曲尾的节奏、响度和音色特征，结合曲风标签估算相邻歌曲的衔接代价。一次 685 首的本地测试中，683 首的位置发生了变化。这个结果只证明程序能够重排，不能证明听感更好。
2. **主页顺序无法稳定接管。** 在所用版本的公开 Workshop API 中，读取曲库并不提供替换主页排序和写回原生歌单的完整接口。修改插件内存中的顺序不会同步改变播放器列表。尝试介入内部 Compose 列表时曾触发非空参数异常和播放器崩溃，且内部类名随版本变化。
3. **外部歌单没有打通导入。** 后续版本能导出 M3U8，但在测试的 Windows 1.20.0 版本上没有验证成功的导入和持续更新流程。存在其他歌单导入页面也不能证明它能读取该文件。强制重写播放队列还会干扰手动插歌和随机播放。

因此 0.8.5 已删除排序开关、后台全库扫描、排序算法和歌单导出。若将来官方提供可写歌单或自定义排序接口，可以优先考虑独立歌单，并验证新增曲目、重复歌曲和手动排序的处理。

## 兼容性与排查

- 混音路径依赖播放器的 BASS 浮点立体声通道。FLAC、Hi-Res 等能否衔接取决于实际解码和输出通道。当前曲短于 16 秒或下一首短于 12 秒时跳过混音。
- 播放器升级可能影响队列读取、状态点或交接。安装包声明曲库读取和类变换权限，播放页状态点依赖内部方法。插件不再定时扫描整个曲库。
- 首次加载模型可能较慢。缓存位于 `%LOCALAPPDATA%\Codex\SpwAiAutomix\edges-v2`，诊断日志在同级的 `status.log`。排查时可搜索 `DSP attached`、`PCM written` 和 `handoff`，分别判断挂接、写入和交接进度。分享日志前请检查个人路径等信息。

## 构建

使用 JDK 25，在仓库根目录运行以下命令。首次构建需联网获取 Gradle 和依赖。

```powershell
.\gradlew.bat :example:plugin
```

安装包输出到 `example/build/libs/`。插件源码在 [example 模块](example/src/main/kotlin/com/gg/example)，入口为 MainPlugin.kt，配置见 [preference_config.json](example/src/main/resources/preference_config.json)。三个 ONNX 文件已随仓库提供。

## 依赖与致谢

| 项目 | 用途 |
| --- | --- |
| [Moriafly/spw-workshop-api](https://github.com/Moriafly/spw-workshop-api/tree/0081b223ded408bed66f400b06889fb3b11f08b0) | 官方 API、Gradle 打包工具和插件示例。本项目替换了示例实现、配置与构建依赖，保留 [Apache 2.0 许可](LICENSE) |
| [CPJKU/Beat This!](https://github.com/CPJKU/beat_this) | 节拍与小节第一拍预测。本项目使用三个 Final 权重的 ONNX 转换版本，见 [MIT 许可](example/src/main/resources/models/BEAT_THIS_LICENSE.txt) |
| [ONNX Runtime GPU 1.24.3](https://github.com/microsoft/onnxruntime) | CUDA 和 CPU 推理 |
| [BASS](https://www.un4seen.com/bass.html) 与 [JNA 5.17.0](https://github.com/java-native-access/jna) | 调用宿主提供的音频解码和 DSP 接口。BASS 由播放器提供 |
| [JTransforms 3.1](https://github.com/wendykierp/JTransforms) | 频谱计算 |

第三方组件及其商标归各自权利人所有。项目与 Salt Player 官方无隶属关系。

## 🎄 碎碎念

作为一个高一学生，能在 GitHub 上写自己的第一个项目我很开心（虽然不懂编程吧）。

感谢 **GPT 6.3 Astra**！也感谢 [GSQZ](https://github.com/GSQZ/SayqzHomePages)，我一直在用他的音乐软件 **TuneFreeNext**。

刚过圣诞节，马上过年了，祝大家新年快乐~~~ 🧨（元旦先好好爽一爽）

🎂 也祝我 27 年立春这一天的 16 岁生日快乐！

顺带附上[我的歌单《我喜欢》](favorites.md)（里面每一首我都下载了，而且尽量都是 Hi-Res、无损……）

🎧 [下载 TuneFreeNext 歌单文件 · 684 首](https://raw.githubusercontent.com/3612617098/spw-ai-automix/main/favorites.m3u8)

喵~ 🐾
