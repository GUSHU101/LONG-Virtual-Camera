# LONG Virtual Camera

LONG Virtual Camera 是面向自有或明确授权测试设备的 Android ARM64 LSPosed 模块。安装一个 APK 即可管理本地视频、图片、可选本地音频和 OBS。日常操作在手机控制面板完成。Windows 主程序、Python UI 和桌面打包入口已从当前源码树移除，历史版本仍可在 Git 中查阅。

## 手机端使用

1. 在支持 libxposed API 102 系统作用域的 LSPosed 中启用模块，只勾选 `system`，按管理器提示重启。
2. 打开控制面板，授权 Root，校验并安装 ARM64 载荷。
3. 选择本地视频、图片或 OBS，按需开启全局摄像头或照片替换。
4. 只有要替换麦克风时才选择音频并打开虚拟麦克风。开关关闭时使用手机自带麦克风。选择本地音频不会切换画面来源。
5. 使用“停止全部并恢复系统服务”结束媒体替换和 Root 代理。对话框也提供“仅停止媒体替换”。

`system` 作用域用于激活模块。相机和音频替换由原生系统服务路径处理，覆盖范围取决于固件及实际使用的 CameraService、gralloc 和 Audio HAL 路径。

## 离线机型目录

打开「设置 → 离线机型目录」可查找安卓机型的品牌、厂商、型号、市场名称和设备代号。点「从全库随机抽取」可随机查看一条机型记录，详情支持复制型号。目录随 APK 打包，随机和搜索均可离线使用。

数据来自 [Device Faker Config](https://github.com/Seyud/device_faker_config) 的固定版本，MIT 许可随 APK 分发。更新目录时，在本地检出目标上游提交，再用 Python 3.11 或更新版本执行 `python tools/import-device-catalog.py <上游仓库目录>`。构建 APK 直接使用仓库内的快照。

## Root 透明代理

在手机 App 的「设置 → Root 透明代理」填写上游地址、端口和认证信息。上方的「本模块代理」开关控制 Root TUN，状态区会单独显示检测到的其他 TUN 接口或透明转发规则。同一行的「测速」可单独测试表单里填写的代理。一次测速通过该代理向 Cloudflare 下载 8 MB，并显示首字节耗时和本次平均下载速率。测试期间可点击「取消测速」。修改上游地址、认证或网关 DNS 后，测速结果会清空。

展开「网络诊断」可以查看拦截启用的 TUN 接口，或 iptables 的协议族、表、入口链和转发链。iptables 检查从系统内置链沿跳转寻找透明转发目标，未挂接的自定义链不影响启用。规则快照读取失败时，启用检查会暂停。

启动时，控制器等待 TUN 接口、双栈路由表和 IPv6 出接口规则就绪，再接管系统流量。若核心退出、路由校验超时或策略写入失败，状态会说明发生在哪一步，并回滚本次接管。

「代理出口位置」在测速成功、上游连通性测试成功或系统代理开启后更新。也可单独点「查询位置」。系统代理开启时，查询通过当前 TUN 向 [GeoJS](https://www.geojs.io/docs/v1/endpoints/geo/) 获取出口 IP 的近似位置。系统代理关闭时，查询通过表单里的代理发送。结果显示查询路径和时间。网络或查询路径变化后，旧结果会清除。点「复制经纬度」可复制 `纬度, 经度`。

同一面板有两个默认关闭的开关。开启时区跟随后，Android 按出口时区显示当地日期和时间，并处理夏令时。语言跟随按出口国家或地区设置首选系统语言，并保留原有备选语言。代理退出后恢复原设置。单独查询或测试节点只显示结果。

点「加密保存」可保留多个节点，已有的单节点记录会自动载入。点「选择已保存节点」填入表单。模块正在代理时，点「切换到表单中的节点」使用新节点。新节点启动失败时，模块会尝试恢复原节点。系统另有透明代理时，状态会显示冲突的入口链。

展开「网络诊断」可修改测试链接、开启定期检查，以及单独验证上游、当前 TUN 或 App 网络。默认链接是 `https://www.google.com/generate_204`。启用时如填入公网 HTTP/HTTPS 链接，先测试上游，再经 TUN 测试同一链接。后一次测试失败会停止代理并验证恢复。测试链接留空时只显示路由检查结果。

「代理网关域名解析」默认优先使用系统 DNS。启用探测时，公网网关域名解析失败会依次尝试 Cloudflare 和 Google HTTPS DNS。也可固定使用系统或任一 HTTPS DNS。该选项只影响代理网关域名。输入 IP 时无需解析。接管后的链接验证遇到系统 DNS 失败时，会尝试仅通过当前 TUN 解析该测试链接。点「加密保存」后，配置和凭据会存入本机的加密记录，下次打开自动填入。可用「删除已保存配置」移除记录和本机密钥。

SOCKS5、HTTP 或 HTTPS 可在「上游主机」粘贴 `主机:端口:账号:密码`。该格式沿用当前选择的协议。也可粘贴 `socks5://账号:密码@主机:端口`、`http://…` 或 `https://…`，由地址自动选择协议。IPv6 地址与端口组合时使用方括号。输入框会拆分地址和认证字段，密码在密码框中显示为掩码。

「接管系统流量」使用 Root 创建 `lvcproxy0` TUN 并安装 IPv4、IPv6 策略路由，无需 Android 的 VPN 授权。局域网、链路本地和组播地址在内核路由层绕行，保留局域网 OBS 拉流路径。模块检查当前网络最多三个局域网 IPv4 DNS，将发往确认返回 Fake-IP 地址的 TCP 和 UDP 53 端口查询转到回环 DNS 入口。查询经所选代理使用 HTTPS 解析，停止代理后恢复原有 DNS 路径。代理页打开时，支持切网的会话会自动检查新网络并更新 DNS 规则。如果代理网关依赖切网前的局域网解析，页面会提示重连。Android 私人 DNS 由系统管理。

路由检查验证专用路由表的 IPv4、IPv6 前缀、策略规则、会话归属记录，以及 Root 和代表性普通应用 UID 的路由。发现更高优先级的外部策略时，面板会提示可能存在部分应用或套接字使用不同路由。「用当前 App 测试 HTTPS 链接」从 App 自身发起请求。链路检查以收到 HTTP 响应为准。开启后台链接检查后，可查看最近一次结果和更新时间。

启动前核对现有 TUN、iptables 的 TPROXY/REDIRECT 和可读取的 nftables 规则。读取失败时暂停接管。新版会话由控制器安装全局策略规则，sing-box 管理 TUN，正常退出时无需按优先级区间清理。急停可取消配置校验和探测，恢复失败时后台会限次重试；无法确认归属的规则会保留并报告恢复未验证。多个独立 Root 工具同时修改策略路由仍可能冲突。代理停止并恢复路由后，系统会按原网络配置联网。本功能需要设备提供 `awk`、`ip`、`flock` 与 `timeout` 等命令。

使用完毕后点「停止代理并验证恢复」。相机、麦克风及代理可独立停止，设备重启后需手动启用代理。

| 上游 | 支持范围 |
| --- | --- |
| SOCKS5 | 支持用户名和密码，UDP 取决于服务器是否支持 `UDP ASSOCIATE` |
| HTTP / HTTPS | HTTP CONNECT，支持认证，公网业务使用 TCP |
| Xray / V2Fly | 分别支持 VLESS / VMess 的标准 TCP + TLS 配置 |
| Hysteria | 支持 Hysteria 2，使用 TLS 和密码认证 |

所有上游由 sing-box 处理。Xray 专有传输和整份第三方核心配置文件尚无导入入口。TLS 连接校验证书，连接到 IP 时可填写证书对应的主机名。启用前应确认网络及 Root 环境能建立所需路由。 [sing-box 1.14.6](https://github.com/SagerNet/sing-box/releases/tag/v1.14.6) · [TUN 参数](https://sing-box.sagernet.org/configuration/inbound/tun/)

## OBS 与画面分辨率

Windows x64 的 OBS 可用 Lua 脚本自动管理本机 MediaMTX。解压官方 MediaMTX 后，在 OBS「工具 → 脚本」加载 `longvc-mediamtx.lua`，选择 `mediamtx.exe`，再点「启动 / 应用中继设置」。勾选「沿用 OBS 本机推流地址」可从已有 OBS 设置读取端口与流路径。脚本配置随 OBS 场景集合保存。 [配置与排查](tools/obs/README.md) · [MediaMTX 下载](https://mediamtx.org/docs/kickoff/install)

1. 在 OBS「设置 → 直播」选择「自定义」，服务器填 `rtmp://127.0.0.1:1935/longvc`，推流码留空。视频使用 H.264，然后开始推流。 [OBS 推流示例](https://mediamtx.org/docs/publish/obs-studio)
2. 用 USB 时，在电脑执行 `adb reverse tcp:1935 tcp:1935`。用局域网时，在脚本勾选「允许局域网拉流」并应用。
3. 在 APK 的「电脑 OBS 拉流」填 `rtmp://127.0.0.1:1935/longvc`（USB）或 `rtmp://<电脑局域网 IP>:1935/longvc`（局域网）。保存后开启相机或照片替换。需要 OBS 音频时，选中 OBS AAC 并打开虚拟麦克风。

也可连接自行管理的 MediaMTX。若该中继启用了读取认证，手机地址可加 `?user=用户名&pass=密码`。RTMP 为明文，适用于可信网络。 [MediaMTX 读取认证](https://mediamtx.org/docs/features/authentication)

低延迟可先用 H.264、1080p、30 fps 和 1 秒关键帧间隔。连接稳定时，可用约 14 Mbps 的 CBR 测试清晰度。OBS 的「视频」中将输出分辨率设为目标尺寸，并检查源素材是否有足够的原始分辨率。使用 x264 时可选 `zerolatency`。使用 NVENC 时可选低延迟调优、关闭 Look-ahead 并设 B 帧为 0。网络持续丢帧时，检查 Wi-Fi 或切换 USB。 [OBS 丢帧排查](https://obsproject.com/kb/stream-connection-troubleshooting) [H.264 码率参考](https://support.google.com/youtube/answer/2853702)

使用 OBS 视频和手机麦克风时，手机端按视频时间戳发布解码帧，在 30 fps 的流上预留约 80 毫秒缓冲。缓冲有上限，积压时优先维持接近实时。启用 OBS 虚拟麦克风时沿用原音视频接收节奏。

OBS、本地视频和本地图片按实际解码分辨率参与替换，支持 1440 × 1080 的 4:3 输入。面板显示实际输入尺寸，短边低于 1080 像素时提示使用更清晰的素材。相机应用决定录像保存分辨率，成片可保留的细节取决于原始素材。

输入停止更新超过两秒时，相机使用原生画面，状态刷新会显示画面停帧。导入本地视频或音频时，应用先验证解码器能读出首帧。正在替换时，应用保留旧来源，直到新来源配置完成并重新启用原有输出。JPEG 拍照按成片显示方向确定裁切，再写入相机要求的像素方向。

本地媒体和 OBS 共用一套 NV21 发布及相机输出管线。支持设备可保留最高 3840 × 2160 或 2160 × 3840 的源画面。预览、录像和拍照依相机实际请求的尺寸生成，并在比例不同时保留比例进行裁切。用 OBS 播放照片时，可用构图脚本把完整内容放入手机可见区域。实际解码分辨率和帧率受设备 MediaCodec、网络和源素材限制。Pixel 的 HDR+ 从替换帧生成的 RAW10 制作照片，成片的清晰度上限取决于源画面在宽高比及数字变焦裁切后保留的细节。 [手机画面构图](tools/obs/README.md#手机画面构图)

## 从源码构建

使用 JDK 21、CMake 3.22 或更新版本、Android SDK `platforms;android-37.0`、Build Tools 37.0.0 和 CI 固定的 Android NDK 27.3.13750724。设置 `ANDROID_NDK_ROOT` 指向 NDK 后，从仓库根目录执行。

```sh
cmake -S engines/camreplace/android -B build/camreplace-android \
  -DCMAKE_TOOLCHAIN_FILE="$PWD/engines/camreplace/toolchains/android-ndk.cmake" \
  -DCR_FEED_ENABLE_RTMP_DIRECT=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build/camreplace-android --parallel
./lsposed-module/gradlew -p lsposed-module :app:assembleDebug :app:lintDebug
python tests/verify_apk.py lsposed-module/app/build/outputs/apk/debug/app-debug.apk
```

Windows 开发机可用 `lsposed-module\gradlew.bat` 执行相同的 Gradle 任务。构建代理载荷需要 Python 3，首次构建下载固定版本的官方 sing-box ARM64 归档并核验 SHA-256，后续使用 `build/proxy-core` 的缓存。APK 检查会分别验证相机载荷和代理核心的 SHA-256 与 ARM64 ELF 架构。

## 从 GitHub 获取 APK

| Actions 入口 | 何时使用 | APK 和下载位置 |
| --- | --- | --- |
| [01 开发调试版 APK](https://github.com/GUSHU101/LONG-Virtual-Camera/actions/workflows/development-build.yml) | 给手机装测试版。点 **Run workflow**，选择分支，填写版本号 | 从该次运行的 **Summary → Artifacts** 下载压缩包，解压安装 `*-development.apk`。应用 ID 为 `com.gushu.longvc.debug` |
| [02 正式发布版 APK](https://github.com/GUSHU101/LONG-Virtual-Camera/actions/workflows/release-build.yml) | 出正式签名包并公开发布。手动填写新版本号，或推送对应版本标签 | 从 [Releases](https://github.com/GUSHU101/LONG-Virtual-Camera/releases) 下载 `*-release.apk`。应用 ID 为 `com.gushu.longvc` |
| [03 自动质量检查](https://github.com/GUSHU101/LONG-Virtual-Camera/actions/workflows/quality.yml) | 推送 `main` 和提交 PR 时自动测试、编译和运行 Lint | 运行摘要显示检查结果 |

版本号格式为 `vMAJOR.MINOR.PATCH`，例如 `v2.0.43`。两个渠道使用各自的应用 ID 和签名，可分别安装。同一渠道覆盖升级时使用等于或高于已安装版本的版本号，并沿用相同签名。

旧 CI 开发包使用过一次性签名，需要先卸载旧 APK，再安装固定签名版。通过控制面板导入的媒体和来源配置保存在独立的 `/data/cr` 下。首次重装后，在 Root 管理器为新安装的 App 恢复授权，并在 LSPosed 恢复 `system` 作用域。打开控制面板，用“校验并安装载荷”加载新 APK 的系统组件。

### 构建签名设置

仓库维护者在 **Settings → Secrets and variables → Actions** 配置对应渠道的密钥。

- 开发调试版读取 `LONGVC_DEVELOPMENT_KEYSTORE_BASE64` 和 `LONGVC_DEVELOPMENT_KEYSTORE_PASSWORD`。开发密钥别名为 `longvc-development`，证书 SHA-256 必须与 `.github/development-cert.sha256` 一致。
- 正式发布版读取 `LONGVC_ANDROID_KEYSTORE_BASE64`、`LONGVC_ANDROID_KEYSTORE_PASSWORD`、`LONGVC_ANDROID_KEY_ALIAS` 和 `LONGVC_ANDROID_KEY_PASSWORD`。可用 Actions Variable `LONGVC_ANDROID_CERT_SHA256` 锁定正式签名证书。

同一正式版本的发布任务串行执行。构建前会检查版本标签和已有发布，发布前会按构建返回的制品 ID 下载，并再次校验 APK 的 SHA-256。GitHub 草稿里的 APK 与校验文件均匹配后才公开发布。同一次运行上传中断时，可以用 **Re-run failed jobs** 从该运行的草稿继续。已有正式版本请继续使用新版本号。

开发构建和正式发布的运行摘要均提供对应的下载位置、构建提交和 APK SHA-256。自动质量检查会链接到开发版构建入口。

当前测试覆盖桌面端移除、APK 契约、恢复故障注入和原生像素布局。设备上的相机、麦克风以及 OBS 全链路仍需在对应固件实测。

[模块操作说明](docs/LSPOSED-ROOT-MODULE.md) · [架构](docs/ARCHITECTURE.md) · [上游代码审计](docs/UPSTREAM-CODE-AUDIT.md) · [许可证及来源](NOTICE)
