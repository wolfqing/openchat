<div align="center">

<img src="docs/design/app-icon-preview.png" alt="openchat 图标" width="96" height="96">

# openchat

**为停电、灾害和人群密集场合准备的离线优先通讯软件。**
没有网络时走蓝牙 LE mesh，有网络时走 Nostr。
不需要账号、手机号和服务器。

[![License: MIT](https://img.shields.io/github/license/wolfqing/openchat?color=2b2b2b)](LICENSE)
[![Latest release](https://img.shields.io/github/v/release/wolfqing/openchat?include_prereleases&label=release&color=FF7840)](https://github.com/wolfqing/openchat/releases)
[![Android CI](https://github.com/wolfqing/openchat/actions/workflows/android.yml/badge.svg)](https://github.com/wolfqing/openchat/actions/workflows/android.yml)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](android/README.md)
[![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)](android/)
[![Protocol: bitchat wire format](https://img.shields.io/badge/protocol-bitchat%20wire%20format-blue)](docs/protocol-spec.md)
[![Reddit: r/openchatapp](https://img.shields.io/badge/Reddit-r%2Fopenchatapp-FF551A?logo=reddit&logoColor=white)](https://www.reddit.com/r/openchatapp/)
[![Status: preview](https://img.shields.io/badge/status-preview-yellow)](#现状)

[**下载 APK**](https://github.com/wolfqing/openchat/releases/latest) ·
[Reddit 社区](https://www.reddit.com/r/openchatapp/) ·
[协议规范](docs/protocol-spec.md) ·
[变更日志](CHANGELOG.md) ·
[路线图](docs/roadmap.md) ·
[参与贡献](CONTRIBUTING.md) ·
[安全政策](SECURITY.md) ·
[English](README.md)

<img src="docs/design/prototype-three-screens-zh.png" alt="v0.7.15 三个界面：Warm Titanium 暖钛浅色下带悬浮 AGSL 液态玻璃底栏的附近频道、OLED 蚀刻黑金库下带 45 度密文斜纹气泡与四步信使接力轨的加密私信、以及 72 刻度方位雷达页" width="100%">

<sub>定义 openchat v0.7.15 的三个界面：Warm Titanium 暖钛浅色下带遥测条与悬浮液态玻璃底栏的「附近」、OLED 蚀刻黑金库下带 Noise 密文斜纹气泡与四步信使接力轨的加密私信、以及附近无人时的 72 刻度方位雷达。</sub>

</div>

---

## 为什么做这个

网络断了之后，一栋楼、一个体育场、一个街区里的手机仍然可以通过蓝牙互相通信。每部手机都替其他手机转发，消息一跳一跳传到该收到的人那里。这就是 [bitchat](https://github.com/permissionlesstech/bitchat) 协议做的事，它的协议、代码和白皮书全部是公有领域。

openchat 是**同一张网络上的独立客户端，MIT 许可**。它按 bitchat 完全相同的线路协议实现，没有增加任何东西；这一点还没有和原版 bitchat 手机实际对过（见[现状](#现状)）。它改变的是这个 App 给谁用、长什么样：

- **给没见过 IRC 的人用。** 断网时装 mesh 通讯软件的人不是终端用户。手机离线状态下，从安装到发出第一条消息三步完成，这是及格线。
- **mesh 看得见。** 信号带告诉你能联系到多少部手机，点开即可查看附近可达的人列表与实时 Mesh 拓扑图、核对指纹或直接发起加密私信。每条消息都显示它经过了几跳。每条私信都有送达路径：已发出、在路上、已送达、已读。附近没人时你看到的是一个雷达和三件可做的事，不是一个空列表。
- **定位于基础设施故障，不是政治。** 地震、台风、运营商故障、音乐节和体育场的基站过载、徒步和航海。它不是翻墙工具，也不会这样宣传。
- **以协议兼容为设计目标。** 一部 openchat 手机应当是每一部 bitchat 手机的中继，反之亦然。与上游的互操作是走出预览阶段的门槛，不是功能。

## 现状

| | 状态 |
|---|---|
| Android 应用 | **v0.7.19 预览版。** 255 个单元测试，APK 9.8 MB，18 种语言。改动见 [CHANGELOG.md](CHANGELOG.md) |
| 设备上试过什么 | v0.7.6 发布前已在 Android 14（API 34）模拟器上实测引导页、冷启动、`MeshService` 前台启动、四个主标签页与公告板，v0.7.2 及更早版本在 Android 15 模拟器上跑过，更早的预览版也在一部真机上运行过；每版验证情况见 [CHANGELOG.md](CHANGELOG.md)。**手机之间的 mesh 还没有实测过**：蓝牙距离、多跳转发、连接数上限、后台表现都没有实地验证。模拟器没有蓝牙 |
| 与原版 bitchat 互通 | **尚未验证。** 按[规范](docs/protocol-spec.md)、上游测试向量和从 bitchat 构建中录得的信封实现；与原版 bitchat 客户端的互通验证是下一个里程碑 |
| 安全审计 | **没有。** 线路上的一切都是上游的；上游做过一次审计（Cure53，2025-11），仍有未关闭的发现 |
| 发布签名 | v0.6.0 起使用专用发布密钥签名，证书指纹在 [SECURITY.md](SECURITY.md)。v0.5.0 及之前的预览版是调试密钥签名，须先卸载 |
| iOS | 未开始 |

不要在「被识别身份会有严重后果」的场合依赖 openchat。App 首次启动时会这样提示。详见 [SECURITY.md](SECURITY.md)。

## 安装

1. 从[最新发布](https://github.com/wolfqing/openchat/releases/latest)下载 APK。需要 Android 8.0 或更新。如果手机上还装着 v0.5.0 及之前的预览版，先卸载：它们是调试密钥签名的，发布密钥无法覆盖安装。
2. 安装前核对文件，尤其是经手机对手机传来的时候。SHA-256 在发布说明和 [CHANGELOG.md](CHANGELOG.md) 里；签名证书指纹在 [SECURITY.md](SECURITY.md)。

   ```bash
   shasum -a 256 openchat-*.apk
   apksigner verify --print-certs openchat-*.apk
   ```

3. 系统询问时允许**附近的设备**，这就是蓝牙权限。在 Android 11 及更早的系统上，同一个请求显示为位置权限，因为当时蓝牙扫描需要它；mesh 不读取你的位置。通知权限可选。麦克风在第一次录音时才申请，相机在扫描验证码时才申请，位置只在你为位置频道点「使用我的大致位置」时才申请，「安装未知应用」只在使用应用内更新安装新版本时才引导开启。
4. 打开**我**标签页，在「把 openchat 传给身边的人」下面点**分享安装包**，把 App 传给身边的手机。请在断网*之前*做这件事。

## 用之前要知道

这是预览版。指望它之前，先了解这几点：

- **它需要别的手机。** 消息能传多远，取决于路上有多少部运行着 openchat 或 bitchat 的手机替它转发。蓝牙一跳在室内大约 10 米，开阔处 30 到 50 米，一条消息最多经过七跳。附近没人时，公开消息谁也收不到；私信会等收件人或能代为携带的手机，最长 24 小时。
- **聊天记录不保存。** 对话只存在内存里。App 被停止或手机重启后就没有了。你的身份、你验证过、收藏过或屏蔽过的人、你的群组、公告板，以及还没送达的私信，会加密保存在手机上。
- **让它一直运行。** 只要 openchat 的通知还在，熄屏后 mesh 照常工作。会停掉后台应用的省电模式也会停掉转发。
- **目前只有 Android。** iPhone 上跑的是 bitchat。openchat 就是为了能和它们通信而做的，而这正是还没验证的部分。
- **它不能隐藏你。** 附近的人看得出你在用这个 App，也能长期认出同一部手机。详见 [SECURITY.md](SECURITY.md)。

## 能做什么

下面每一项都按 bitchat 的线路格式实现，并有单元测试覆盖。这不等于实地试过，试过什么见[现状](#现状)。openchat 唯一增加的是本机的东西：怎么把 mesh 画在屏幕上。

### 完全没有网络时

- **附近。** 一个带签名的公开频道，蓝牙范围内所有人可读，逐跳转发。长消息自动分片重组。
- **私信**，Noise XX 端到端加密，有送达和已读回执。转发的手机读不到内容。
- **私密群组**，最多 16 人。创建者在每次变动时签署成员名单和新密钥；消息用群密钥封装、由作者签名，像公开消息一样洪泛转发，但只有成员能读。目前仅支持文字。
- **公告板。** 发一条公告，保留 1、3 或 7 天，可标为紧急，可随时撤下。公告在手机之间传递，也通过历史同步传播，两天后才到的人也能看到。
- **存储转发。** 发给不在范围内的人的消息被封装后交给最多三部附近的手机代为携带，直到遇见收件人。每部手机发布八把一次性预密钥。用其中一把封装的消息具有前向保密：事后偷到手机也解不开。发件人手里没有对方的预密钥时，消息改用对方的长期密钥封装，没有这层保护。
- **历史同步。** 后加入的人从邻居那里拿到最近 15 分钟的公开消息，以及公告和预密钥。
- **照片和语音条**，公开或私发。**半双工实时对讲机（实时对讲）**：在「附近」或私信顶部点「对讲」（或点左下角 `+` 选择「实时对讲」）展开对讲抽屉，按住圆盘即可实时发射——同一时刻仅一人讲话（信道占用锁定），配起讲/结束提示音，听过即走不留气泡。
- **当面验证**，用二维码加 Noise 挑战；以及**担保**：你验证过的人会告诉你的手机他们验证过谁，这些人的名片上会出现一个灰色对勾。
- `/ping` 和 `/trace` 显示到某人的往返时间、跳数和估算路径。想用的人有 IRC 风格命令：`/msg /who /block /fav /group /pay /drop /help` 等。
- **洪泛保护**，与 bitchat 一致：一个发送者可以一次发五条，之后每秒一条；同一段文字可以同时出现三次，之后每两秒一次。超出的隐藏，但仍然转发。

### 有网络时

- **位置频道**，基于 Nostr，按 geohash 划分，每个格子一个匿名密钥，用一个地球仪选区域：拖动、捏合、点击。与 bitchat 用同一批中继，所以房间是共享的。位置便签 24 小时后消失。
- **mesh 桥接**，默认关闭。打开后，「附近」的消息也通过你所在街区格子（约 1.2 公里）的中继传递，使用不可关联的格子密钥，让同一区域内的两个蓝牙孤岛互相听见。有网络的桥接手机还会服务周围没网络的手机：它们在位置频道发的内容经它发出，发给不在范围内的人的消息也作为密封投递件停放在中继上。
- **互相收藏的人之间通过 Nostr 私信**，使用 bitchat 的信封格式，在蓝牙够不到时使用。
- **默认走 Tor，失败即关闭。** 中继流量经过 Tor；Tor 不可用时不会有任何明文流量发出。位置频道消息带一点工作量证明，让活跃的发送者能越过按发送者的限流。
- `/pay` 发送 Cashu 电子现金代币；消息里的代币显示为一张卡片，带金额、铸币方、备注和「在钱包中打开」按钮。App 从不与铸币方通信。

### 安全与日常

- **没有账号、手机号和邮箱。** 密钥在首次启动时生成，并随机分配一个呼号昵称（可在「我」标签页随时修改或重新随机）；每个名字都带一个由密钥派生的 `#xxxx` 后缀，重名的人不会被混淆。
- **连点三下左上角的 logo**，擦除一切并换一个新身份。没有确认对话框，这是刻意的。「我」标签页里还有一个带确认的「清空所有数据」按钮，给无法快速连点三下的人。擦除会把旧密钥清零、让 Tor 换上新的入口节点重启，并丢弃仍以旧身份排队的一切。它不依赖后台服务：即使 mesh 没在运行，手机上存的东西也会被清掉。
- **默认安静。** 通知只显示「新消息」，没有名字、地点和正文，除非你打开预览；锁屏上无论如何都是安静的。收到的照片在点开前显示为粗糙色块。
- **离线分享 App。** 通过蓝牙或快传把 APK 发给身边的手机。不需要应用商店，而应用商店打不开的时候这一点很重要。
- 熄屏后继续转发。扫描按占空比进行，三分之二的时间在休息。可以在 mesh 上和每个位置频道里屏蔽人。支持 @提及。支持读屏软件。
- **全局默认防截屏与防录屏。** 所有页面、弹窗、抽屉与扫码界面默认开启 `FLAG_SECURE`（Android 13+ 同时关闭多任务缩略图），不设关闭开关，默认阻止系统截屏、录屏及切后台预览泄露。
- **Tor 上游代理与隐私诊断日志。** 支持自动识别系统代理与手动配置 SOCKS5/HTTP 上游代理，并在设置页提供一键导出/复制诊断日志（仅记录 Tor、网络与代理事件，绝不记录聊天、密钥或联系人；紧急抹除时同步清零）。
- **Warm Titanium 暖钛浅色与 OLED 蚀刻黑金库深色双主题**（默认跟随系统），去繁就简的钛灰/纯黑层级配信号橙焦点色、蚀刻纹理加密私信气泡、滚花圆形对讲按键，底部保留悬浮 AGSL 液态玻璃折射栏（Android 13+ 原生实时折射，Android 8–12 平滑降级），全界面纯矢量图标。
- **18 种语言**，包括从右到左的阿拉伯语和波斯语。未指定时默认英文；机器初译，欢迎母语者校对。

完整的功能与文件对照、测试套件说明见 [android/README.md](android/README.md)。

## 截图

<table>
<tr>
<td align="center"><img src="docs/design/prototype-nearby-zh.png" alt="Warm Titanium 暖钛浅色下的附近频道：悬浮 AGSL 液态玻璃导航栏、多跳遥测条、跳数徽章与身份徽记" width="210"><br><sub><b>附近（暖钛浅色）。</b>3 直连 / 11 可达，呈现多跳覆盖与信使捎带状态，底部保留悬浮液态玻璃折射栏。</sub></td>
<td align="center"><img src="docs/design/prototype-ptt-zh.png" alt="半双工实时对讲抽屉：信号橙 3D 蜂窝滚花圆形 PTT 按键与实时声波电平" width="210"><br><sub><b>实时对讲。</b>纯蓝牙 1 跳半双工实时语音，配防滑蜂窝滚花圆形 PTT 按键与实时声波电平条。</sub></td>
<td align="center"><img src="docs/design/prototype-private-zh.png" alt="OLED 蚀刻黑金库下的加密私信：45 度斜纹 Noise 密文气泡与四步零知识信使接力轨" width="210"><br><sub><b>私密（OLED 蚀刻黑金库）。</b>斜纹蚀刻 Noise 密文气泡，配连线式四步零知识信使接力进度轨。</sub></td>
<td align="center"><img src="docs/design/prototype-empty-zh.png" alt="附近暂时安静：72 刻度方位雷达、今日搜到人数与三项即时离线能力" width="210"><br><sub><b>附近暂时安静。</b>断网空态呈现 72 刻度方位雷达与三项立即可用的离线能力。</sub></td>
</tr>
</table>

<p align="center"><img src="docs/design/screenshot-globe-zh.png" alt="地球仪选点：深色地球上有海岸线和城市名，准星下选中的 geohash 格子用橙色勾出，下方是「进入这个频道」按钮" width="240"><br><sub><b>选择位置频道。</b>真实截图：v0.7.2 运行在 Android 15 模拟器上。拖动旋转，捏合缩放，准星下的格子就是频道。</sub></p>

<sub>上面四张按 v0.7.15 暖钛浅色 / OLED 蚀刻黑金库定稿视觉渲染（真机安装包已默认全局开启 <code>FLAG_SECURE</code> 防截屏）；设计理由见 [docs/design/ui-direction.md](docs/design/ui-direction.md)。示例昵称均为历史人物。</sub>

## 与 bitchat 的关系

| | bitchat | openchat |
|---|---|---|
| 线路协议 | bitchat 的 | **按完全相同来实现**：同样的数据包、Noise 握手，以及群组、公告板、桥接、预密钥和 Nostr 格式。尚未与原版客户端实际对过 |
| 代码 | iOS：公有领域。Android：GPL-3.0 | 用 Kotlin 从零写成。**不含任何 bitchat 源码。** GPL 的 Android 代码从未读过 |
| 许可 | Unlicense / GPL-3.0 | MIT |
| 给谁用 | 刻意的「IRC 风格」 | 没见过 IRC 的人 |
| 看到什么 | 终端风格的聊天 | mesh 本身：信号带、跳数、徽记、送达路径、雷达 |
| 定位 | 通用 | 基础设施故障 |
| 关系 | — | 独立客户端。与 bitchat 项目无关联，未经其背书 |

协议是从公有领域的 iOS 源码整理成 [docs/protocol-spec.md](docs/protocol-spec.md) 的，这份三十节的字节级规范此前并不存在。如果你在做任何需要和 bitchat 通信的东西，这份文档和 [docs/bitchat-protocol-notes.md](docs/bitchat-protocol-notes.md) 本身就可能有用。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/protocol-spec.md](docs/protocol-spec.md) | openchat 实现的线路规范：数据包、转发、Noise 会话、信使、同步、群组、公告板、桥接、预密钥、Cashu、实时语音，以及 mesh 如何显示 |
| [docs/bitchat-protocol-notes.md](docs/bitchat-protocol-notes.md) | 上游协议实际在做什么，带数据、审计历史和未关闭的 issue |
| [docs/phase0-findings.md](docs/phase0-findings.md) | 183 条 App Store 评论和 764 个上游 issue 的分类；项目启动前的 go/no-go |
| [docs/design/ui-direction.md](docs/design/ui-direction.md) | 界面方向：两层、五个元素、为什么让 mesh 看得见 |
| [docs/roadmap.md](docs/roadmap.md) | 阶段、退出条件，以及项目在什么条件下停止 |
| [CHANGELOG.md](CHANGELOG.md) | 每个版本的改动、测试数和 APK 哈希 |
| [SECURITY.md](SECURITY.md) | 如何报告漏洞、范围、发布签名 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 三条规则、DCO、动手前先问什么 |
| [NOTICE](NOTICE) | 第三方组件和公有领域数据 |

## 从源码构建

需要 JDK 17 和带 platform 36 的 Android SDK。

```bash
cd android
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties   # macOS；Linux 上通常是 $HOME/Android/Sdk
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

调试版 APK 在 `app/build/outputs/apk/debug/`。发布版用 `assembleRelease` 构建（R8，仅 ARM，约 9 MB），签名密钥从不在仓库里的 `android/keystore.properties` 读取；没有这个文件时回退到调试密钥。每个 PR 上 CI 会跑单元测试、lint，以及调试版和发布版两种构建；精简工具读不懂 Kotlin 元数据时直接判失败。

## 参与贡献

欢迎 issue、互操作报告、翻译和实地笔记。三条规则是硬性的，[CONTRIBUTING.md](CONTRIBUTING.md) 解释了原因：

1. **净室。** 读过 bitchat-android 源码的人不能向这里贡献 Kotlin 代码。MIT 许可建立在这一点上。
2. **互操作是发布门槛。** 任何破坏与原版 bitchat 手机兼容的改动都不会发布。
3. **定位不可协商。** 不做翻墙功能和宣传，不宣称未经审计的安全性。

提交需要按 [Developer Certificate of Origin](https://developercertificate.org/) 签字。没有 CLA。

## 路线图一句话

先做 Android，从零开始、对照规范：已做到 v0.7.19。接下来是与原版 bitchat 手机做互通验证，然后 iOS，然后在一次防灾演练或一个人群密集场所做一次真实试点。每个阶段的退出条件和终止条件在 [docs/roadmap.md](docs/roadmap.md)。

## 名字

「openchat」是临时名，和 GitHub 上几个无关的 LLM 项目重名。正式名待定，改名后仓库会自动重定向。

## 许可证

本仓库全部内容采用 MIT，见 [LICENSE](LICENSE)。不含任何上游代码。App 内置的第三方库和公有领域数据列在 [NOTICE](NOTICE)。

## 致谢

建立在 bitchat 贡献者的工作之上，他们把协议放进公有领域的决定让独立客户端成为可能。与他们无关联，未经其背书。地球仪里的海岸线、边界和城市位置来自 Natural Earth，同样是公有领域。

<div align="center">
<sub>如果你觉得「普通人在断网时也能用的 mesh 通讯软件」值得存在，点亮右上角的 Star 能帮更多人找到它。</sub>
</div>
