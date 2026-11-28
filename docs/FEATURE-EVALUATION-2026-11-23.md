# DiPlay 功能与体验扩展评估

- 日期：2026-11-23
- 依据：`C:\diplay\all_apks\`（车机 92 个 APK 的清单解析）+ 当前源码（`2973118` + `9a83315`）
- 性质：**评估与取舍建议，不含实现**。所有"车机侧可绑定"结论都来自 APK manifest / dex 静态解析，标注为「待实车验证」的项目必须在车上试一次才能当真。
- 一句话：**DiPlay 的渲染和主题引擎已经跑在数据前面，缺的是数据源和车机联动；而车机侧恰好有一整套 exported 的 AIDL / 广播等待接入。**

---

## 修订记录（2026-11-23 16:xx，据用户反馈复核）

| 项 | 原结论 | 复核后 |
|---|---|---|
| F1 高德限速 | 值得翻案，M | **否决**：CarPlay 导航时车载高德不运行 → 没有路线就没有 `limitedSpeed`/`camera*`；iAP2 仪表导航流里也没有限速字段（全仓库无 `speedLimit`）。用户判断正确。 |
| F5 封面主色氛围灯 | 需要新做，M | **已经实现**：`IncallMusicRhythm` 已在"算出封面主色 → 重绘成单色图 → 交给车机 VehicleSettingService 做 Palette → 灯色跟随"。剩下的工作是实车验证与打磨，不是开发。 |
| 切源换官方接口 | 泛泛提了一句 | **暂缓（用户决定）**：现网运行正常，不动。分析与 A/B 层迁移方案归档在 §2 F0，需要时再取。 |
| F9 主题分享（iPhone） | 未评估终端 | **可行**：车机起 HTTP 服务，iPhone 用 Safari 上传主题包即可（三种联网方式都在同一子网）。详见 F9。 |

---

## 0. 结论（先看这里）

### 挖到的 4 个"矿脉"

| # | 车机侧能力 | 证据 | DiPlay 现状 | 价值 |
|---|---|---|---|---|
| M1 | **车况属性服务** `ICarPropertyServiceAIDL` | `com.iflytek.autofly.customservice.CustomCarPropertyService`，`exported=true`，无 `android:permission`；action `com.iflytek.autofly.customcarpropertyservice`；接口 `com.iflytek.autofly.carproperty.aidl.ICarPropertyServiceAIDL` | 只有大灯 + 车速/转速/里程/续航（且走 `com.wt.n2048` 进程的厂内通道） | 挡位、油量、车门、胎压、空调、驾驶模式……一次打通全部主题数据 |
| M2 | **高德 JSON 协议** `IJsonProtocolInterface` | `com.autonavi.amapauto.protocol.service.JsonProtocolService` `exported=true`，action `com.autonavi.amapauto.aidl.json_protocol_service`；dex 内字段 `limitedSpeed` / `cameraDist` / `cameraIndex` / `cameraSpeed` / `cameraType` / `routeRemainDis` | 完全没用（只和 incall 交互） | **限速 + 电子眼**：补上此前评估里被判"做不到"的能力 |
| M3 | **incall proxy SDK** | Amap APK 内带整套 `com.incall.proxy.*`：`ICarControlInterface`、`ICanInterface`、`IAirConditionInterface`、`ISourceInterface`、`IDualInteractiveInterface`（含 `ICustomThemeCallBack` / `IDualInterThemeSetCallBack`）、`ICarPlayInterface`、`IMusicPlaybackService`、`IVoiceClient/HostInterface`；`IncallCommonService` 里还有 `IBinderPool`、`IDmsInterface`、`IFaceIDInterface` | 只用逆向出来的裸 binder 事务 + 广播 | 投屏激活/切源可以换成官方接口；还能拿到 CAN、空调、人脸、DMS |
| M4 | **座舱广播 / Intent 面** | `ATMOSPHERE`、`CarWash`、`MEDIA`、`REMOTE_KEY`、`VoiceKey`、`TtsService`、`WAKEUP_PROPERTY`、`business.response`、`CarCameraService.takeCloud` | 未接入 | 氛围灯主色、语音双向、抓拍、场景联动 |

### 如果只做 3 件事

1. **F2 车况数据打通**（M1）—— 主题引擎的 `gear/turn/hazard` 条件字段**已经写好**（`CustomThemeSpec.kt:144`、`ThemeData.kt:32`），只是长安车上没有数据源；打通后所有现有主题能力立刻升级。工作量 M。
2. **F5-c 氛围灯"通话后秒恢复"** —— tx11 律动源回调 + 通话结束补推封面（+ 可选"仅颜色静态模式"）。S 级，直接解决"蓝牙媒体音频开着时来电打断氛围灯"的痛点。
3. **F9 主题分享**（样品 APK 已出）—— iPhone Safari 上传主题包到车机，已在真机验证链路；上车确认后按 README 搬进 DiPlay 正式版。

> 已否决：F1 限速（高德在 CarPlay 时不运行）。已暂缓：F0 官方接口迁移（现网正常，不动）。已实现待验证：F5 封面主色氛围灯。详见正文。

### 明确不建议做

- **行车中可交互的小游戏**：车辆行驶中要求注意力，做成"停车才可玩"又几乎没人用；且事故责任风险不该由这个 App 承担。
- **DEX 插件主题**：已有专门评估（`cluster/自定义主题-插件化可行性评估.md`），结论是不做。
- **替换/修改系统 Launcher、系统 APK**：OAT 校验 + 保修 + 升级全崩，收益不值。
- **依赖 DVR 录制控制**：`com.incall.dvr` 的 `DvrService_` 是 `exported=false`，只有 `KeyService_` 开放，做不出可靠的"碰撞抓拍"。
- **承诺上架长安皮肤商店**：`com.changan.skinmarket` 只有 `MainActivity` + 一个非导出 `MarketIntentService`，没有对外发布接口。

---

## 1. 车机侧能力盘点（92 个 APK）

### 1.1 与 DiPlay 直接相关的包

| 包名 | 角色 | 关键组件 | 可接入性 |
|---|---|---|---|
| `com.incall.interactive` | 双屏/投屏（当前主力） | `DoubleInteractiveService`（action `com.incall.double.INTERACTIVE_SERVICE`）`exported=true` | 已用 |
| `com.iflytek.autofly.platformservice` | 座舱平台服务 | 23 个 action，`CustomCarPropertyService`/`DashboardService`/`CustomKeyService`/`CustomAudioService`/`CustomSystemService`/`CustomDmsService` 等均 `exported=true` 且无权限声明 | **未用，最大矿脉** |
| `com.iflytek.autofly.launcher` | 桌面 | `AtmosphereService`（`launcher.action.ATMOSPHERE`）、`CarWashService`、`ButtomControlService`，均 `exported=true` | 未用 |
| `com.iflytek.autofly.mediagroup` | 媒体中心 | `RemoteService`/`KeyEventService` `exported=true`；action `MEDIA`、`REMOTE_KEY`、`INTENT_MEDIA_PLAY_SERVICE` | 未用 |
| `com.iflytek.autofly.voicecoreservice` | 语音核心 | action `VoiceKey`、`WAKEUP_PROPERTY`、`TtsService`、`voice.recognize.request`、`business.response`；`TtsService`/`SpeechClientService` | 未用 |
| `com.autonavi.amapauto` | 高德车机版 | `JsonProtocolService`/`ProtocolService` `exported=true`；`AUTONAVI_STANDARD_BROADCAST_RECV`、`carplay_navigation_activated` | 只用了 incall 的 10116/10117 |
| `com.incall.apps.commonservice` | incall 公共服务 | `AirConditionerService`、`CarCameraService`（含 `takeCloud`）、`CommonPhoneService`、`VehicleSettingService` 全 `exported=true` | 未用 |
| `com.changan.aiassist` | 长安 AI 助手 | `AiAssistService`/`IflytekService` `exported=true`；VPA 广播 `vpa_action_xiaoan`/`vpa_action_gungun` | 未用 |
| `com.incall.apps.aiservice` | 座舱 AI（地平线） | `AIService`/`AIKeyService` `exported=true`，action `hobot.intent.action.START_AI_SERVICE` | 未用 |
| `com.changan.skinmarket` | 主题商店 | 仅 Activity，无对外服务 | 暂不可接 |
| `com.incall.dvr` | 行车记录仪 | `DvrService_` 非导出，`KeyService_` 导出 | 只能发按键，不能控制录制 |
| `com.eryanet.vlink` | 原厂手机互联（Erya AutoLink） | `USBDeviceBR`、`SysKeyEventService` | 需要关注共存/USB 抢占，不接 |

### 1.2 DiPlay 已有的"对外面"

接入车机的同时，DiPlay 自己也需要一个稳定入口，否则每个新功能都要改一堆地方：

- `BenchClusterReceiver`（`common/src/main/AndroidManifest.xml:131`）已经是一个可用广播面：`BENCH_SWIPE`（切仪表模式）、`BENCH_THEME`（换主题）、`BENCH_LAMP`、`BENCH_VEHICLE`（注入车况）、`BENCH_DATA`。
- `MapEmbedService`（`AndroidManifest.xml:112`）是给 Launcher 的 `SurfacePackage` 接口。
- **建议**：把 `BENCH_*` 收敛成一个正式 API（例如 `com.shilapi.xcertplay.CONTROL`，带 `switch_mode` / `set_theme` / `media_next` / `query_state` 参数），然后车机的语音、场景、桌面才能调它。这是"反向集成"的地基，成本 S。

---

## 2. 好玩的功能（按投入产出排序）

### F0（已暂缓，仅归档）官方接口迁移：把"逆向裸 transact"换成正式 AIDL

> **2026-11-23 决定：暂不做。** 用户判断现网投屏/切源正常，不为"更规范"去动主链路。以下分析保留备查。

#### 结论

**能换，而且换的不是"另一套服务"，就是 DiPlay 现在连着的那条 binder。** 它实现的是 incall 的官方接口
`com.incall.serversdk.interactive.IDouInteractiveManager`（53 个方法），DiPlay 目前用 `Parcel.transact`
裸调了其中 5 个，其余 48 个没碰。

#### 证据

从 `IncallDoubleServer`（`com.incall.interactive`）的 `IDouInteractiveManager$Stub.onTransact` 反解出
**code → 官方方法名** 的完整映射（`packed-switch` 53 项，code 1..53）。DiPlay 对应关系（`InCallClusterBridge.kt:915-935`）：

| DiPlay 裸调用 | 官方方法 | 语义 |
|---|---|---|
| `txWrite(b, 21, [1,0])` | `sendSlidingEvent(int,int)` | 滑屏事件 |
| `txWrite(b, 8, [mode,0])` | `sendLVDSACKResponse(int,int)` | LVDS/屏幕模式 ACK |
| `txWrite(b, 1, [0])` | `sendSwitchLVDSFinishEvent(int)` | 切源完成 |
| `txBinder(b, 29, cb)` | `registerNavigateCallback(INavigateCallback)` | 注册导航回调 |
| `txBinder(b, 30, cb)` | `unRegisterNavigateCallback(INavigateCallback)` | 注销 |

语义完全对得上，说明裸 code 就是这套 AIDL 的 code，**不存在"另一套官方接口"需要找服务**。

#### 没用的 48 个方法里，直接对得上产品需求的有

| code | 方法 | 能干什么 |
|---|---|---|
| 37/38/39/40 | `sendMediaSource` / `sendMediaPlayTime` / `sendMediaAlbum` / `registerMediaCallback` | 把 CarPlay 媒体信息（源、时长、封面/歌名）推给车机仪表或媒体 UI；车机侧原本只知道自己的播放器 |
| 42/43/44/45 | `sendCallInfo` / `sendCallTime` / `sendCallHead` / `registerPhoneCallback` | CarPlay 来电推到车机仪表（DiPlay 已解析 iAP2 通话状态，正好接上） |
| 11/12/15 | `sendThemeOperation` / `sendThemeFile` / `registerThemeInfoCallback` | 官方主题通道：把主题文件推给车机仪表、读车机当前主题信息 |
| 14 | `sendWeatherAndTimeInfo` | 天气/时间上仪表，不用自己做卡片 |
| 35/36 | `sendVoiceStatus` / `sendVoiceResult` | 语音状态/结果上仪表（配 F6） |
| 4/51 | `send360trigEvent` / `notifyUseCamera` | 触发 360 影像/拍照 |
| 7/6 | `sendScreenACKResponse` / `sendLogACKResponse` | 屏幕/日志 ACK（现在是投屏链路的隐性依赖） |

#### 怎么做（分两步，第一步零行为变化）

- **A. 纯迁移（S，0.5–1 天）**：把 `IDouInteractiveManager` 的 AIDL 从反编译结果重写出来（方法签名已知，全是
  `int/boolean/String/IBinder`，NoSuch简单），生成 Proxy/Stub，替换上面 5 处裸调；行为逐位对齐，日志对比
  `tx21/8/1/29/30` 与新方法结果一致就算通过。**收益：魔数消失、异常语义正确、后续方法可枚举。**
- **B. 增量启用（M）**：按上表挑能力，每个方法一个开关，先在 debug 里打日志验证返回值/车机反应，
  再决定上不上。优先 `sendMediaAlbum`（音乐信息进车机）、`registerPhoneCallback`+`sendCallInfo`（来电上仪表）。

#### 那"真正的切源接口"呢

还有一层更新的 `com.incall.proxy.*` SDK（`ISourceInterface.requestSource/releaseSource/getSourceStack`、
`IDualInteractiveInterface.setSource/sendData/sendFile/setIPTheme`），那是 chinatsp 框架层，客户端通过
**`android.os.ServiceManager.getService("coagent.source")` / `("com.carui._dualinter_ui_service")`** 取 binder
（见 Amap 里 `com.incall.proxy.ServiceConnection.connectService()` 的实现）。

限制很硬：**高德是 `android.uid.system`（sharedUserId）才能这么取**。DiPlay 是普通 sideload 应用（untrusted_app），
`ServiceManager` 找 vendor 服务大概率被 SELinux 拒。

验证与取舍：
1. 下次上车先跑 `adb shell getenforce` + `dumpsys`；再在 debug 包里加一次性探针，反射调 `ServiceManager.getService("coagent.source")`，看是 null 还是 SecurityException。
2. 若允许（permissive/放行）→ `ISourceInterface.requestSource("carplay", true)` 就是最正统的切源，可替换广播序列。
3. 若被拒 → 想用只能把 DiPlay 装成系统应用（root 推送 `/system/priv-app` + 关 SELinux 限制），这和"普通 APK 覆盖安装、配对数据不丢"的分发方式冲突，**不建议**为它牺牲分发；继续用 A 层官方接口即可。

> 安全提醒：所有新启用的方法都先只读/无副作用验证（例如先 `getClusterVersion`、`getCustomTheme` 这类读接口），
> 再开写接口。投屏激活是主链路，A 层迁移必须保留旧路径开关，出问题一键切回。

### F1（已否决）仪表限速 + 电子眼提醒

**否决理由**：用户指出——CarPlay 导航时车载高德并不运行。静态看确实如此：

- 高德 `JsonProtocolService` 只提供"高德自己在导航/巡航"时的数据；DiPlay 去 bind 它只会把高德进程拉起来，但没有路线就不会有 `limitedSpeed`/`camera*`。
- CarPlay 侧的仪表导航流（iAP2 → `0x5201/0x5202` 解码）没有限速字段，全仓库搜 `speedLimit`/`limitedSpeed` 零命中。

所以这条从"值得翻案"改回 **C 级，不做**。除非将来出现"高德后台巡航也持续下发限速"的实测证据，否则不再投入。

**顺带结论**：想显示限速只剩两条路——(1) 车机原生导航自己跑起来（和 CarPlay 冲突，不做）；(2) iPhone 侧把限速塞进 CarPlay HUD 字段（iOS 不提供，做不到）。

### F2 车况数据打通（M1）

**为什么好玩/有用**：所有"数据驱动主题"的前提。挡位 P/R/N/D、转向灯、双闪、油量/续航、车门开合、胎压、空调温度、驾驶模式——一旦进 `ThemeData`，主题就能做：开门问候动画、上坡/运动模式换配色、低油量呼吸灯、胎压警示、停车状态机。

**现状**：`ThemeData.kt` 已定义 `gear/gearRaw/gearText/turnLeft/turnRight/hazard/turnLeftBlink/turnRightBlink`（`:32-40`），`CustomThemeSpec.kt:144-148` 也已有条件字段；`CarLampSource.java:211` 实现了从 `0x21410320 / 0x2141342A / 0x11400400` 读挡位——但这三个是**BYD 已验证**的属性，长安车上大概率 `available=false`，所以现在字段恒为 0。

**怎么做**
1. 先探针：在 `CarDataMonitor` 里加一次性"属性清单转储"（只读），把 `GEAR` / `TURN` / `FUEL` / `DOOR` / `TIRE` / `HVAC` 相关 ID 全打出来；或者直接绑 `ICarPropertyServiceAIDL` 试读（它按名字/ID 取属性，`com.iflytek.autofly.customservice.CustomCarPropertyService`，`exported=true`）。
2. 拿到通道后，`CarLampSource` 增加对应 reader，`CarDataMonitor.State` 扩展字段，`ThemeData` + `ClusterMapPresentation.themeData()`（`:790`）填值。
3. WPF 制作器加数据面板（已有"数据模拟器"需求，正好一起做）。

**工作量** M–L（探针 0.5 + 通道接入 1–2 + 字段与主题 1–2）。**风险**：`CustomCarPropertyService` 的方法可能在运行时校验调用方 uid（Binder 内部检查静态解析看不到），所以**第一件事是试绑定**，失败再退回"`com.wt.n2048` 进程内读 `CarPropertyManager`"这条已被验证的路子。

### F3 彩蛋与成就（零代码，纯主题）

**为什么好玩**：现在就能做，不用改 App。引擎已支持 `rules`（边沿/滞回/冷却）、`states`、`sequence`、`intro`、`vector`、`spectrum`、`@cover`。

可做的现成点子：
- 里程每 10000 km：仪表放一次烟花（`minOdo` + `pulse` + `sequence`）。
- 生日：`clock` 条件 + 开场动画（`intro`）。
- 节日：按日期切主题（做 4 套节日主题，双指切换即可）。
- 首次连接 CarPlay：一次性开场（`intro` 已支持只播一次）。
- 低油量：`range` 条件呼吸 + 文案（续航数据已实测可用）。

**工作量** S（每套主题 0.5 天）。**风险** 无（不动 App）。

### F4 中控悬浮卡扩展（已有机制）

**为什么有用**：`CenterMapOverlay.kt` 已能把 CarPlay 地图作为悬浮卡放在任意 Launcher 上（`TYPE_APPLICATION_OVERLAY`，API 26+，本车 API 28 可用），但**只做了地图**。长安的桌面（`com.iflytek.autofly.launcher`）不认 Android 小组件，所以浮层是唯一可行路径。

可以加：
- "正在播放"卡：封面 + 歌名 + 歌手（数据已有：`lastPortholeInfo`）；
- "下一步导航"卡：箭头 + 距离 + ETA（`ClusterTurnGuidance` 已有）；
- 连接状态角标：CarPlay 已连/未连/重连中；
- 卡片位置/大小已记忆，扩展时沿用同一套拖动/缩放逻辑。

**工作量** S–M（每卡 0.5–1 天）。**风险** 低；注意 `SYSTEM_ALERT_WINDOW` + `GET_USAGE_STATS` 两个权限要一次引导到位（设置页已有提示串）。

### F5（已实现，待验证与打磨）氛围灯：封面主色驱动

**复核结论：这不是新功能，0.2.28 的代码里已经有了。** 链路（`common/src/main/java/com/shilapi/xcertplay/hud/IncallMusicRhythm.kt`）：

1. CarPlay 封面到达 → `CarPlayHostActivity:6325` 调 `ambientRhythm.onArtwork(bitmap)`；
2. `pickHue()`：按 **24 个色相桶**、用饱和度/明度加权投票选出封面主色相（`:380-410`）——自己算是因为车机只认 24 色；
3. `redraw(hue)`：把主色相重绘成 512×512 单色相高亮渐变图（`:413-432`），保证车机 Palette 必然取到这个颜色；
4. `pushCover()` → `musicAlbumPicture(path)`（事务 4）交给 `com.incall.apps.commonservice` 的 `VehicleSettingService`，车机 `decodeFile` + Palette 取色 → 灯色跟随封面；
5. 同时 `setAudioSessionId`（事务 2）+ `musicRhythmSwitchOn`（事务 3）+ 播放状态（事务 1/9）把 CarPlay 音乐会话交给车机，让车机自己的 Visualizer 做 PCM 律动。

即：**颜色跟封面走、亮度/节奏跟音频走，两件事都已经打通**。

**剩下的工作（S）**
- 实车验证：换歌时灯色是否变化、切换是否太慢；暂停/来电/Siri 时是否回静态色；日志里 `Ambient: album picture -> true` 是否稳定。
- 确认"必须关蓝牙媒体音频"是否仍成立（`musicRhythmSwitchOn` 的设计意图就是抢律动源，注释写"车机自己的播放器从不调用它"；若仍需关，说明该固件服务端另有判断）。
- 打磨项：相近封面色量化跳变、暗色封面兜底、颜色切换加过渡、拆出"跟随封面颜色"独立开关。

**不需要**再走 `AtmosphereService` 的 Intent 路线——它能做的（氛围灯模式/开关）已被现有事务覆盖，且属于 chinatsp 层，权限更麻烦。

#### F5-b 能不能"直接推颜色"：普通 APK 不行

先把 `IVehicleSettingService` 的全部 12 个方法（从 Stub 的 packed-switch 反解，code 1..12）列清楚：

| code | 方法 | 说明 |
|---|---|---|
| 1 | `setMusicPlayStatus(I)` | 播放状态 2=播放 |
| 2 | `setAudioSessionId(I)` | 交给车机分析的 AudioTrack session |
| 3 | `musicRhythmSwitchOn(Z)` | 声明自己是律动源 |
| 4 | `musicAlbumPicture(String)` | **唯一的颜色入口**：图片路径，车机自己 Palette 取色 |
| 5/6 | `putElement(String,String)` / `getElement(String)` | 通用键值，无证据支持颜色键 |
| 7 | `resetData()` | — |
| 8 | `setRemoteAction(Z,I,IVehicleSettingListener)` | 通用远程动作 |
| 9 | `setMusicLightPlayStatus(Z)` | 灯状态（新固件） |
| 10 | `getMusicRhythmSwitchState()` | 读律动源标记 |
| 11 | `registerMusicRhythmSwitchListener(IRhythmChangeListener)` | **DiPlay 未用**：律动源变化回调（`onMusicRhythmChange(Z)`） |
| 12 | `unregisterCarPropertyListener(IRhythmChangeListener)` | 注销 |

**结论：这条能被普通 App 绑定的服务里没有颜色接口**，颜色只能走 tx4 的图片 + 车机 Palette。

真正能"直接给颜色/亮度"的是 CAN 层：
- `ICanInterface.setCarSettingOption("Option_AtmosphereLightColorSet"/"Option_AtmosphereLightBrightnessSet"/"Option_AtomsphereLightColorBarSet", value)`、`setMusicLightMode(I)`、`setMusicLightSong(String)`、`stopMusicLight()`
- `ICarControlInterface.setRhythmMode(B)` / `setRhythmPlaySwitch(B)` / `setRhythmEnterSwitch(B)`

证据：这些 `Option_*` 键只出现在 `com.incall.apps.vehiclesetting`（氛围灯设置界面）里；而 `ICanInterface`/`ICarControlInterface` 属 `com.incall.proxy.*`（chinatsp 框架），客户端靠
`android.os.ServiceManager.getService("coagent.*" / "com.carui.*_ui_service")` 取 binder —— ROM 里用它的高德是 `android.uid.system`。
普通 sideload 的 DiPlay 大概率被 SELinux 拒。**所以"直推颜色"与 F0-B 是同一道权限墙，不建议为它牺牲分发方式。**

而且即便拿到 CAN 层，收益也有限：**色相本来就由 DiPlay 完全控制**（自己算主色、自己重绘单色图，车机 Palette 必取到），车机只会再量化到 24 色并固定饱和度/明度。直推颜色多出来的自由度只是"饱和/亮度/免掉一次写文件+解码"。

#### F5-c 电话打断氛围灯：能改善到"秒级恢复"，不能做到"通话期间不断"

现象：车机蓝牙媒体音频开着时，来电会让音频路由/焦点切到 HFP，车机律动引擎可能把源切走且不回接；CarPlay 侧的播放状态也可能不变，`onPlaybackChanged(true)` 不触发，于是灯色/律动停在被打断的状态。

能做的（都在 DiPlay 侧，S 级）：

1. **注册 tx11 `registerMusicRhythmSwitchListener`**：现在只靠 tx10 每 3 秒轮询，被抢走最多要等一轮；有回调就能在车机切源瞬间重设，恢复从"最多 3 秒/直到换歌"降到"回调即恢复"。
2. **call-end 分支补 `pushCover()`**：`IncallMusicRhythm.kt:453-460` 通话结束只重设了 source + session，没有重推封面；若车机在通话时把灯色重置成默认色，颜色要等下一次换歌才回来。
3. **"仅颜色（静态）"模式**：只发 tx1(playStatus)+tx4(封面)，不发 session/tx3 —— 颜色不依赖音频会话，电话就打断不了颜色；代价是没有 PCM 律动。车机是否在无 session 时仍应用封面颜色**待实测**（代码注释说 status>0 才解码图片，有戏）。
4. **彻底免关蓝牙媒体音频**：需要"抢音频源/路由"的权限（`IAudioServiceAIDL` / `ICarControlInterface.setRhythmMode`），还是系统身份；不建议。

结论：能做到的最好程度是**通话结束立刻恢复（含颜色）**，做不到"通话期间不断"。真正"不断"只能系统身份。

### F6 语音双向联动（M4）

两个方向：

1. **车机语音 → CarPlay**：`com.iflytek.autofly.VoiceKey`、`WAKEUP_PROPERTY`、`business.response` 这些广播里能拿到识别结果/意图；做一张关键词表（"上一首/下一首/暂停/切仪表/切主题/导航回家"）映射到 DiPlay 控制。方向盘语音键 DiPlay 已在拦（`VOICE_KEY_SHORT_PRESS_MS` 那段），这套是给"唤醒词"和方控以外的入口用。
2. **CarPlay 事件 → 车机播报**：来电/导航提示时用 `TtsService`（`com.iflytek.autofly.TtsService`）让车机念一句，比自己塞 TTS 引擎稳。

**工作量** M–L。**风险** 中高：广播 schema 是逆向出来的，系统升级会变；建议**先只做词表+日志**，成功了再开关上线。

### F7 行程 / 油耗 / 0-100（纯本地，零权限）

- **行程卡**：停车后仪表显示本次行程（距离、时长、平均速度、续航消耗）——`speed/odo/range` 都有，App 内加 `TripTracker`（S）。
- **0-100 计时**：`speed` 边沿检测 + 计时器，主题显示（S）。注意：仅作为封闭路段玩具，文案必须带提示。
- **油耗**：需要 `FUEL_LEVEL`，等 F2 探针结果（汽油车大概率在册，但按文档教训必须单独查 `isPropertyAvailable`）。

**工作量** S–M。**风险** 低；只加法，不改现有链路。

### F8 一键抓拍 / 360 影像（M4，探索性）

`com.incall.apps.commonservice` 的 `CarCameraService` 导出，并带 `com.incall.apps.start.CarCameraService.takeCloud` 这个 action——字面就是"云端抓拍"。可做"方控/悬浮按钮一键抓拍沿途风景，存相册，仪表闪一次快门动画"。**先只做绑定探路 0.5 天**，不通就放弃（别投入）。

### F9 主题分享闭环（纯 App + 网络）——iPhone 端已确认可行

**结论：iPhone 不需要装任何 App，用自带 Safari 就行。** 关键前提是"手机和车机在同一 IP 子网"，而这一点在三种 CarPlay 联网方式下**天然成立**：

| 车机联网方式 | iPhone 位置 | 能否访问车机 HTTP |
|---|---|---|
| 车载热点（MANUAL_HOTSPOT） | iPhone 是车机热点的客户端（CarPlay 就是这么跑的） | 能，车机 IP 就是 AirPlay 的 `hostAddressText`（如 192.168.43.1） |
| Wi-Fi Direct（WIFI_P2P） | iPhone 加入车机 GO 的组 | 能，同组同子网 |
| 现有 Wi-Fi / 同 LAN（EXISTING_WIFI） | 同一路由器 | 能（路由器需关闭客户端隔离） |

**为什么 iPhone 端零成本**：iOS Safari 支持 `<input type="file">`，可以直接从"文件"App 里选 `.zip`（制作器导出的主题包），
JS 用 `FormData`/`fetch` POST 到车机；不需要 iOS 权限、不需要私有协议、不需要 Ad-Hoc 签名。

**实现要点**
1. DiPlay 起一个极简 HTTP 服务（`ServerSocket` 手写即可，车机无需 root；`INTERNET` 权限已有），只监听 CarPlay 用的那个接口。
2. 车机中控显示大号 URL + 一次性 token（可再生成二维码，用 ZXing core 约 500 KB）。
3. 上传页：拖选/选择 `.zip` → 进度条 → 成功后自动刷新主题列表，可选"立即切换"。
4. 服务端校验（必须做）：token 正确、Content-Length 上限（如 50 MB）、zip 内必须有 `theme.json`、拒绝路径穿越/软链、只保留白名单扩展名（png/jpg/webp/gif/json/svg）。
5. 传到 `files/themes/<name>/`，复用现有目录扫描 + 切换逻辑（`porthole_theme_folder` 那套）。

**工作量** M（2–3 天）。**风险**：写文件 = 攻击面，安全校验一项都不能省；建议默认关闭、设置里显式开启，且只在"已连接 CarPlay"时监听。

**当前可用的过渡方案**：制作器 adb 推送（已有）；或把主题包放 U 盘/文件管理器拷进主题目录。

#### F9 样品已交付（2026-11-23，v2 扫码 + 目录可配）

- 目录：`C:\diplay\themeshare-sample\`；APK：`theme-share-sample.apk`（288 KB，debug 签名 v2+v3，包名 `com.shilapi.themeshare.sample`）
- 不依赖 Gradle：`build.ps1` 走 javac → d8 → aapt2 → jar 加 dex → zipalign → apksigner；二维码用 `libs/zxing-core.jar`（3.5.3）
- **车机屏幕显示二维码**，iPhone 相机/微信扫码直开上传页（URL 含 6 位令牌，可一键更换）
- **主题目录可配置**：默认 `/data/local/tmp/diplay-themes`；「修改目录」提供预设 + 手动输入；
  不可写时按 默认 → DiPlay 主题目录 → `/sdcard/DiPlayThemes` → 应用目录 回退，并在屏幕写明原因与 adb 修复命令
- 上传页显示「解压到：<目录>」，上传后车机解压、页面刷新已装列表
- 已在 OPPO Android 15 真机实测：二维码截图用 zxing 解码 = 屏幕 URL ✅；页面/令牌/403/上传/单层子目录/缺 theme.json/路径穿越/目录对话框 全部符合预期
- 车机注意：`/data/local/tmp` 属于 `shell:shell` 且常被 SELinux 拦，普通 App 写不了；装 DiPlay 时样品会自动回退到
  `/storage/emulated/0/Android/data/com.shihab.diplay.hudtest/files/themes`，把 DiPlay「自定义主题目录」填同一路径即可直接生效
- 车机（API 28）待上车实测；正式版建议把 `ThemeShareServer` 搬进 DiPlay，直接写自己的 `files/themes`，免掉存储权限与路径设置

#### F9 已集成进 DiPlay（2026-11-23，debug 包已验证）

- 设置页新增「主题上传」页面，**位于「诊断与关于」与「问题」之间**（`GROUP_THEME_UPLOAD`，rail 顺序 `system → theme_upload → help`）
- 页面内容：二维码 + 上传地址 + 令牌 + 上传目录；上传目录就是 `CustomThemeRepository.themesDir()`，与「仪表盘」主题选择同源
- 去掉了样品里的「修改目录」「复制地址」两个按钮（目录由 DiPlay 设置决定，地址由二维码承载）
- 上传成功 → 在页面显示「已上传主题：名称（N 个文件）」并重建设置页，仪表盘主题列表立即包含新主题
- 服务生命周期：只在本页面打开时监听（进页面启动、切走/离开/onPause 停止），端口默认 8090，令牌 6 位
- 代码：新增 `ThemeUploadServer.kt`、`ThemeUploadQr.kt`（zxing core 3.5.3）；`DiPlayActivity` 加 rail 项、分组常量、`themeUploadControls()`、生命周期钩子
- 真机（OPPO，模拟设置页）已验证：页面/二维码渲染、HTTP 200、令牌校验、zip 上传落盘到 DiPlay 主题目录、成功提示、切组停服/回组重启；车机（1920×720）待上车确认观感
- **v2 热更新**：设置 → 仪表盘 →「取景窗主题」下新增「刷新主题」按钮；上传成功、修改主题目录都会重扫列表并
  通过 `themeSelectionListener` 让运行中的 CarPlay 立即重载当前主题（**不需要断开重连**）。同名覆盖上传时选择项
  不变、不会自动重载，所以上传回调里显式触发一次重载。实测：上传「热更新测试」后主题弹窗立即出现该主题；
  刷新按钮日志 `Theme refresh: N custom themes, reapplied=...`

### F10 驾驶员识别 → 自动主题（M3，谨慎）

`IncallCommonService` 里带 `IFaceIDInterface` / `IFaceIDListener`、`IDmsInterface`（DMS 疲劳/分心）。想象空间很大（识别到谁上车就切谁的主题/座椅/歌单；疲劳时仪表变柔和并提示休息）。**但**：人脸数据属敏感信息，本地处理也要给出明确开关与说明；DMS 状态和车机自身告警可能冲突。**建议先只读、只显示、不做任何自动动作**，或干脆不做。

---

## 3. 体验优化（UX，按投入产出排序）

| # | 问题 | 建议 | 证据/现状 | 工作量 |
|---|---|---|---|---|
| U1 | 连接失败后用户不知道下一步 | 失败原因中文化 + 一键"重新配对/换后端" | `CarPlayStatus` 已有丰富状态，只是 UI 没解释 | S–M |
| U2 | 等待 iPhone 时界面空 | 主题化等待页（可用自定义主题画"正在等待 iPhone…"），复用主题引擎 | `onStatus(WaitingForPairedIphone)` 已有事件 | S |
| U3 | 设置项太多（几十项） | 搜索框 + 分组折叠 + "常用"置顶；保留现有 hint 文案 | `DiPlayActivity` 设置页 | M |
| U4 | 声音/音量语义 | 媒体/导航/通话分开已有；补"通话时自动降导航音量" | 音频通道映射已支持 | S |
| U5 | 夜间仪表刺眼 | 夜间自动降低仪表主题亮度（纯主题层面可做，不碰系统亮度） | 车灯状态已有 | S |
| U6 | 出问题只能截图 | 诊断一键打包（日志+截图+设备信息 zip 到 U 盘/分享） | 导出已有，缺打包 | S |
| U7 | 掉帧/发热无法定位 | 帧率看门狗：连续掉帧自动从"整屏镜像"降级到"仅导航"并记录 | 调试层已有 FPS | M |
| U8 | 多台 iPhone | 记住上次设备，优先重连；连接界面显示"上次是 XXX" | — | S–M |
| U9 | 上车要手动点 | 已有开机自启；补"熄火/断开后自动回到原车机界面" | `BootReceiver` 已有 | S |
| U10 | 硬键接管不完整 | `CustomKeyService`/`HardKeyService` 导出，可做"方向盘媒体键/自定义键"全量映射表 + 开关 | 现在只拦了语音键/部分媒体键 | M |
| U11 | 主题切换有黑屏间隙 | 切换遮罩已有；可在同一 tick 内完成 detach/attach，减少一帧闪烁 | `theme_switch_overlay` | S |
| U12 | 小组件在长安桌面不可用 | 改用悬浮卡（F4）而不是 AppWidget；顺便核实 `NavigationWidget` 的 `exported=false` 是否影响第三方启动器识别 | `AndroidManifest.xml:99` | S |

---

## 4. 建议的落地顺序

### 迭代 1（不依赖深挖，1–2 周内可全做完）
- F3 彩蛋主题包（S）
- F4 悬浮"正在播放/下一步"卡（S–M）
- F7 行程卡 + 0-100（S）
- U1 / U2 / U6 / U9（S）
- 收敛 `BENCH_*` → 正式控制广播（S）

> 这一批**不需要碰车机私有接口**，风险最低，用户当天就能看到变化。

### 迭代 2（一个实车会话探路，然后定方案）
- F2 车况探针（0.5 天，只读）→ 拿结果决定挡位/油量/门/空调要不要做
- F1 限速/电子眼（M2，先做一个只读 demo 验证 JSON）
- F5 氛围灯主色（M4）
- F8 抓拍探路（0.5 天，不通就砍）

### 迭代 3（依赖迭代 2 的结论）
- F6 语音双向
- F9 主题分享闭环
- U3 设置页重构、U7 帧率看门狗
- （可选）F10 只读显示

---

## 5. 每个功能的验证手段（照着做就能验）

| 功能 | 验证方式 |
|---|---|
| F1 | `adb logcat -s DiPlay` 看高德绑定成功 + JSON 里 `limitedSpeed` 非空；仪表与限速牌一致 |
| F2 | 探针日志打印属性清单，确认 `GEAR`/`FUEL`/`DOOR` 有值；主题里 `{gearText}` 随换挡变化 |
| F3 | 改系统日期/里程条件，主题触发对应动画 |
| F4 | 回到桌面，卡片出现在桌面且点击回 CarPlay；重启后位置/大小保持 |
| F5 | 打开开关后氛围灯随封面主色变化；关闭后恢复车机原生律动 |
| F6 | 说"下一首"看 CarPlay 是否切歌；日志打印原始识别文本 |
| F7 | 开一段路后停车，仪表显示行程数据 |
| U1/U2 | 拔掉 iPhone 电源/关蓝牙，看提示是否给出可操作建议 |

---

## 6. 附：验证过程中的已知坑

1. **属性必须逐个查 `isPropertyAvailable`**，不能按族推断（转向灯教训：大灯可用、雾灯/双闪不可用）。
2. **Binder 静态"exported=true"不等于运行时可用**：有些服务在方法里查 `Binder.getCallingUid()`，普通应用会被拒。所以每个 M/L 项都先做 **0.5 天只读探路**。
3. **`com.wt.n2048` 进程通道仍然是最稳的车况来源**（已验证），`ICarPropertyServiceAIDL` 只当增强，不做唯一依赖。
4. 改 `ThemeData`/`CustomCondition` 时必须保持"旧主题零变化"，新增字段一律可选、缺省=当前行为。
5. 新增数据源全部要做 `NaN/未知` 降级，**不能用 0 兜底**（否则低油量/低续航提示会误报）。
6. 所有"向车机系统发起"的能力（氛围灯、语音、抓拍）都要有开关 + 断开时还原，否则会留下脏状态给原车机。
