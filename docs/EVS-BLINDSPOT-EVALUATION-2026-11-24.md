# EVS 盲区补位评估（转向灯 / 双闪 / 倒车 → 仪表出画面）

- 日期：2026-11-24
- 来源项目：<https://gitee.com/jiuyueji/evs-probe>（本地 `C:\diplay\evs-probe`，**已重新拉取最新 HEAD `736e720`，2026-11-24 09:29**）
- 目标：把 evs-probe 已实车跑通的「打灯/倒车 → 仪表显示对应视角」接进 DiPlay
- 性质：**评估，不含实现**；所有结论都对照最新 evs-probe 源码与 DiPlay 现有代码

---

## 0. 结论（先看）

**可行，而且比预想的简单：DiPlay 已经具备这个功能所需的 3 个前提，唯一的新东西是 EVS 取流。**

| 前提 | DiPlay 现状 | 结论 |
|---|---|---|
| 车辆状态（左/右转向、双闪、R 档） | 已有：`CarLampSource`（0x21400A36/A38、0x2940341B、0x21410320）+ `LampReaderService`（跑在 `com.wt.n2048` 进程）+ `CarDataMonitor`（100ms 轮询，`State.turnLeft/right/hazard/gear` 齐全） | **不用再写**，ID 与 evs-probe 的 `CarState.java` 完全一致 |
| 仪表显示通道 | 已有：`ClusterMapPresentation`（Presentation，长安 path 为全屏窗口，`rootView` 是 FrameLayout）+ ext-screen 激活与保活（`InCallClusterBridge`） | **不用再写**，比 evs-probe 的 `ClusterBridge`+`ClusterMirror` 更省事 |
| 取流 | **没有**；需要从 evs-probe 移植 EVS 客户端 | 新增，约 1–2 天代码 + 联调 |

推荐方案：**在 DiPlay 自己的仪表 Presentation 里加一个自绘 overlay View**，显示 EVS 四宫格流裁出的左/右/后视角。
不新开 Presentation、不重复激活 ext-screen、不碰中控画面。

工作量：**5–8 人日 + 2–3 次上车**（阶段 0 用 0.5–1 天先证明「DiPlay 进程能取到 EVS 帧」，这是全部结论的前提）。

---

## 1. evs-probe 最新版给我们的确定结论（可直接引用，不必重验）

| # | 结论 | 出处 |
|---|---|---|
| 1 | EVS 走 binder：服务 `ca.car.evs`，接口 `changan.car.evs.ICarEvsCoreService`，`transact(4)` = `sendMessage(EvsMessage)`；EvsMessage = `int messageId + Surface + List<Data>` | `src/camprobe/EvsCore.java` |
| 2 | 起流：`sendBool(1001, surface, {cameraType}, false)`；**data 必须是 `[int, boolean]` 两个元素**，少一个抛 `ServiceSpecificException` | `docs/14` §3.1 |
| 3 | 停流：`send(1002, null, null)`；重新起流前必须先 1002 并等 ~700ms（否则 activate 早退、cameraType 被丢） | `docs/14`、`AutoService.SETTLE_MS=700` |
| 4 | `cameraType`：0=前 1=后 2=左 3=右 4=四宫格；**四宫格一条流 + `srcRect` 裁切**，切视角 <40ms、不重建流 | `docs/14` §3.1/§5.2 |
| 5 | 四宫格每格：左上=前、右上=后、左下=左、右下=右（4K 时 1920×1080/格） | `docs/14` §5.2 |
| 6 | **一条连接同时只服务一个 Surface**，双路并发第二路恒 0 帧 | `docs/14` §3.4 |
| 7 | 拿不到 4 路真正独立流：硬件层已合成 5120×960，App 只能拿合成后的画布 | `docs/14` §四 |
| 8 | 尺寸矩阵都通：1620×1080 / 1920×1080 / 2560×1440 / 3840×2160；但**有效分辨率上限约 810–960 宽**，4K 只是放大 | `docs/14` §3.2/§3.3 |
| 9 | **注册只比对传入的包名字符串**，`com.incall.dvr` 等内置名可借；成功后有帧 | README、`docs/14` |
| 10 | 4K 内存坑：reader 3 buffer + direct buffer + 2 Bitmap ≈ 198MB，切视角峰值翻倍 → OOM。已改成 2 buffer + 双 Bitmap 复用 | `docs/14` §5.3 |
| 11 | 已实车验证的行为规则（`AutoService`）：左→左视角、右→右视角、双闪/倒车/左右同打→左右并排；松手后 **2s 防抖** 再隐藏 | `AutoService.reasonOf/apply/stopDebounce` |
| 12 | 仪表可用区 **1920×610**（物理 1920×720，底部 110px 被饰板遮挡），摆位建议按 610 建画布 | `docs/15` |
| 13 | 倒车影像在中控、AVM 走独立渲染路径；**用户实车确认 EVS 预览不占用摄像头，不影响 DVR / AVM / 原生 360** | `docs/16` §一/§三、用户实车 |

---

## 2. 推荐集成方案（A：仪表内嵌 overlay）

```
CarDataMonitor(已有, 100ms, com.wt.n2048 进程)
      │ State.turnLeft / turnRight / hazard / gearRaw
      ▼
BlindSpotController（新，common）
      │ 状态机：优先级 + 松开立即关闭（用户要求不做 2s 防抖）
      ├──► EvsClient（新）：ca.car.evs → register/subscribe → 1001[4] → ImageReader(1620×1080, RGBA)
      │        └─ 双 Bitmap 交替填充 → 当前帧 + 当前 srcRect（左/右/双）
      └──► ClusterBlindSpotView（新）：自绘 View，drawBitmap(frame, srcRect, dstRect)
               ▲ 挂在每个 ClusterMapPresentation.rootView 的最上层
CarPlay 镜像/导航流（现有 TextureView）——不受影响，overlay 只是多画几笔
```

与 evs-probe 的 `AutoService + ClusterBridge + ClusterMirror` 相比，DiPlay 省掉了：
- 不需要自己发激活序列（DiPlay 的 `InCallClusterBridge` 已经在发，且只允许发一次）
- 不需要自己建 Presentation / 找 display / 冷启动补建（DiPlay 全有）
- 不需要常驻前台服务保活（DiPlay 会话期间本来就常驻）

### 2.1 新增组件

| 组件 | 内容 | 位置 |
|---|---|---|
| `EvsClient` | EvsCore 的 Kotlin 版：bind/register（借名回退）/subscribe/1001/1002；ImageReader 1620×1080 RGBA + 双 Bitmap；首帧看门狗、断流重试、1002 700ms 等待 | `common/.../evs/EvsClient.kt` |
| `BlindSpotController` | 状态机（优先级、可见性、立即关闭）、把各相机帧/布局广播给渲染器 | `common/.../evs/BlindSpotController.kt` |
| `ClusterBlindSpotView` | 自绘 Bitmap；位置/大小/圆角/边框；只在有帧时可见 | `common/.../evs/ClusterBlindSpotView.kt` |
| `ClusterMapPresentation` 增加 | `fun attachOverlay(view: View)` / `fun detachOverlay(view: View)`（把 view 加到 rootView 最上层） | 现文件小改 |
| `CarPlayHostActivity` 增加 | 会话开始时若开关开 → 启动 CarDataMonitor（已有引用计数）+ EvsClient + Controller；把 overlay 视图挂到 `clusterLayers.values + clusterPresentation`（三处创建点统一走一个 helper）；会话结束/开关关 → 1002 + 释放 + 停 monitor | 现有文件小改 |
| 设置页 | 「补盲」分组：开关、事件下拉（含 2/3/4 指手势事件）、每事件可增删多个视角、每行位置/缩放/旋转/裁剪 | `DiPlayActivity` |

### 2.2 状态机规格（沿用 evs-probe 已验证行为，按 DiPlay 场景微调）

| 车辆状态 | 显示 | 依据 |
|---|---|---|
| R 档（`gearRaw == 8`） | 左右并排（后视已在中控原生倒车影像里，仪表补两侧盲区） | evs-probe `reasonOf(rev)=3` → dual |
| 双闪 | 左右并排 | 同上 |
| 左转且右转同时 | 左右并排 | 同上 |
| 左转 | 左视角（四宫格左下裁切） | 同上 |
| 右转 | 右视角（四宫格右下裁切） | 同上 |
| 全部松开 | **2s 防抖**后隐藏（转向灯闪烁，不能一闪一关） | `stopDebounce=2000ms` |
| 有事件但无帧 | 不显示黑块；状态栏/日志给出「EVS 无帧」，5s 重试 | evs-probe `firstFrameWatchdog` |

位置建议（1920×610 可视区，避开 DiPlay 现有导航卡）：
- 单侧：右下角 `x=1260..1900, y=250..610`（约 640×360）
- 左右并排：底部左右两个 640×360
- 后续可复用 evs-probe `docs/15` 的 `cx/cy/h/rot` 模型做拖动摆位（纯绘制，零额外开销）

---

## 3. 三个必须先解决的问题

### 3.1 EVS 授权（必须借名注册）——中风险

车机的 `evsauth_config.json` 明确了白名单（evs-probe 仓库里保存了这份配置，共 19 个包）：

```
com.incall.dvr / com.incall.interactive / com.incall.apps.commonservice /
com.iflytek.autofly.carinfo / com.incall.apps.aiservice / com.incall.imageuploadservice /
com.incall.apps.carcamera / com.changan.evstool / com.iflytek.autofly.launcher /
com.incall.apa.dvr / com.incall.evs.manager / com.incall.live / com.incall.apa.park /
com.incall.dvr.share / com.incall.apps.vehiclesetting / com.incall.apps.funbox /
com.incall.tboxservice / com.evsprobe.rs / com.evsprobe
```

**DiPlay 的包名 `com.shihab.diplay.hudtest` 不在名单里，所以必须借名**（服务端只比对 `register(pkgName)` 传进来的字符串，evs-probe 已实测借 `com.incall.dvr` 出图正常 198 帧）。

实现顺序：自己的包名 → `com.incall.dvr` / `com.incall.live` / `com.incall.evs.manager` / `com.changan.evstool` / `com.incall.apps.carcamera` / `com.incall.dvr.share` → 扫描含 `dvr`/`evs`/`carcamera`/`changan` 的已装包。

这只是鉴权字符串，不修改系统、不替换 DVR 进程；成功后日志打印实际生效的身份名，便于排查。分发到其他车时同一套回退逻辑自动适配。

### 3.2 EVS 预览不占用摄像头 —— **用户实车确认**

- 同一时刻只有一个 Surface 能收帧（evs-probe 已证双路并发第二路 0 帧）。
- **2026-11-24 用户实车确认：EVS 预览不占用摄像头，不影响 DVR / AVM，也不影响原生 360。**
  → 按「会话内常驻 EVS 预览」实现，首帧最快，不需要让路逻辑。

### 3.3 性能与内存 —— 中风险

- **不要 4K**：evs-probe 踩过 198MB OOM。DiPlay 本身已有 CarPlay 解码器，再加 4K 更危险。
- 推荐 **1620×1080**：ImageReader 2 buffer（~14MB）+ 双 Bitmap（~14MB）≈ **28MB**；四宫格单格 810×540，放到 640×360 的仪表小窗足够。
- 若嫌不够清晰再试 1920×1080（≈50MB），必须实测掉帧。
- 绘制只在 overlay 的 dst 矩形内（`canvas.drawBitmap(bmp, src, dst, paint)`），不做全屏重绘。
- DiPlay 的硬规则「画面优先级最高」：EVS 收帧/绘制必须在独立线程，且可设帧率上限（15/30fps 可配），不得阻塞 CarPlay 渲染。

---

## 4. 风险清单

| 等级 | 风险 | 说明 / 对策 |
|---|---|---|
| — | 预览与原生 360/DVR 冲突 | **已确认不存在**（2026-11-24 用户实车）：EVS 预览不占用摄像头，不影响 DVR/AVM/原生 360 → 常驻即可 |
| 中 | 借名注册在目标车上失败 | 回退列表 + 自动扫描 + 日志给出实际身份；上车验证一次 |
| 中 | 性能：CPU/内存吃紧导致 CarPlay 掉帧 | 1620×1080、帧率上限、独立线程、只画小矩形；上车用 DiPlay FPS 调试层对比 |
| — | 倒车场景 | 已确认不占用摄像头，无需让路 |
| 中 | 冷启动/断流：会话开始时 EVS 还没 ready | 首帧看门狗 + 5s 重试 + 无帧不显示 |
| 低-中 | 遮挡安全：overlay 挡住导航关键信息 | 默认右下小窗、可调；Y 必须 <610；不覆盖转向卡/ETA 卡区域 |
| 低 | 分发到其他车型相机类型/尺寸不同 | 尺寸降级链 1620→1920→4K；cameraType 用四宫格最通用 |

**明确不做（evs-probe 已证明是死路）**：Camera2 取车外摄像头、EVS HIDL 反射、devType 枚举、读录像文件、双路并发独立流。

---

## 5. 落地阶段与工作量

| 阶段 | 内容 | 交付判据 | 工作量 |
|---|---|---|---|
| 0 | DiPlay 里加一个**调试入口**（设置页临时卡片或隐藏手势）：打开 EVS → 在**中控屏**显示四宫格 + 左/右裁切 + 状态（授权名、帧率、尺寸、内存） | DiPlay 进程能稳定出帧；确认借名身份；确认 1620×1080 下 CarPlay 主屏不掉帧 | 0.5–1 天 |
| 1 | `EvsClient` + `BlindSpotController` + overlay View + 挂到仪表 Presentation；状态机（用现有 CarDataMonitor） | 打灯/双闪/R 档时仪表出现对应画面，松开 2s 消失；无帧时不出黑块 | 2–3 天 |
| 2 | 设置页（开关/位置/大小/帧率）+ 断流重试 | 设置持久化 | 1–2 天 |
| 3 | 实车调优：位置遮挡、延迟、帧率、内存、与 DVR/AVM 共存、冷启动 | 对照 §6 清单全过 | 1–2 天 |

合计 **5–8 人日 + 2–3 次上车**。

---

## 6. 上车验证清单

| # | 项目 | 判据 |
|---|---|---|
| 1 | 首帧 | 打开开关/打灯后 ≤1.5s 出画面；日志出现 EVS 授权名与帧计数 |
| 2 | 延迟与跟随 | 左转灯亮到画面出现 ≤1.5s；左右切换 ≤40ms（四宫格裁切，不重启流） |
| 3 | 松开隐藏 | 转向灯回位后 2s 内消失，不闪烁 |
| 4 | 与 CarPlay 共存 | 仪表同时有 CarPlay 画面 + 盲区小窗；CarPlay 主屏帧率/仪表帧率无明显下降 |
| 5 | 原生 360/DVR | 已确认不占用摄像头；常驻时原生 360、倒车影像、DVR 均正常（2026-11-24 用户实车） |
| 6 | 录像不受影响 | 打灯/倒车期间 DVR 录像文件继续增长（参照 evs-probe `dvr-record-check.sh`） |
| 7 | 内存 | `dumpsys meminfo com.shihab.diplay.hudtest` 长时间运行不持续上涨（1620 档 ≤+60MB） |
| 8 | 冷启动 | 先开 DiPlay 再上电仪表，仪表就绪后盲区功能自动可用 |
| 9 | 关闭开关 | 关掉后 1002 停止预览，内存回落 |

---

## 7. 需要用户确认的设计选择

1. ~~位置与大小~~ → 已确认：见 §8 的方案（事件下拉 + 每事件一套 4 视角布局）
2. **常驻 vs 事件开启**：用户已确认 EVS 预览不占用摄像头、不影响 DVR/AVM/360 → 常驻（首帧最快）。
3. **倒车显示什么**：默认后视角单路（可自行叠加左右视角）。
4. **是否要中控也显示**：不建议（与原生倒车影像重叠）。
5. **是否要开放给自定义主题**：**不做**（用户已明确）。

---

## 8. 设置页设计（用户方案）与效果图

### 8.1 结论：方案可行，能直接落在 DiPlay 现有设置框架里

- 新增 rail 项 **「补盲」**（建议放在「仪表盘」之后）；右侧一个 section 卡片即可，不需要新页面框架。
- 事件下拉 = 现有 `choice()` / 弹窗单选；4 个视角行 = 现有 `toggle()` + `EditText` + `SeekBar`；按钮 = 现有 `button()`；全部是 DiPlay 已有控件。
- 数据量很小：4 事件 × 4 视角 × (开关 + X + Y + 缩放) = 64 个值，一个 JSON 存 SharedPreferences 即可。

### 8.2 数据模型（建议）

```kotlin
enum class BlindSpotEvent { LEFT_TURN, RIGHT_TURN, HAZARD, REVERSE }

data class BlindSpotSlot(
    val visible: Boolean = false,
    val x: Int = 0,          // 左上角 X（1920×720 画布，有效 Y < 610）
    val y: Int = 0,          // 左上角 Y
    val scale: Float = 1f,   // 0.2 .. 1.0，相对「默认尺寸」的倍数；宽高比固定，不变形
)

data class BlindSpotLayout(
    val event: BlindSpotEvent,
    // 顺序固定：FRONT / REAR / LEFT / RIGHT
    val slots: List<BlindSpotSlot>,
)
```

- 每个事件保存一套 `BlindSpotLayout`，共 4 套。
- `默认尺寸` 由代码常量给出（不存盘、不可编辑），`scale` 只乘默认尺寸 → 永远按 16:9 比例缩放，不会变形。
- 位置存「左上角 + 缩放」，UI 输入和边界 clamp 都简单；与 evs-probe 的 `cx/cy/h` 模型可互相换算（`x = cx - w/2`、`y = cy - h/2`）。

### 8.3 几何规格（2026-11-24 最终确认）

> 用户已明确：**所有视角共用同一个基准尺寸**；基准按仪表盘 1920×610 可视区的**高度**等比放大；
> 默认每个视角都是**居中填充**可视区；缩放范围 **20%–200%**，默认 100%。

```
可视区 1920×610
基准（16:9，按高度 610 等比）= 1084×610
默认位置（居中）= x (1920-1084)/2 = 418, y = 0
四个视角默认完全一样：418,0 · 1084×610（居中填满可视区）
```

- 100% = 1084×610；20% ≈ 217×122；200% ≈ 2168×1220（超出部分由用户自己负责）。
- 宽高比固定（`BASE_W/BASE_H` 一次性算出，所有视角共用），不会出现宽高分别拉扁。
- 每个事件保存各自一套 `{visible, x, y, scale}`，**遮挡不自动避让**。默认布局：
  - 左转 → 只开**左视角**，居中填充 418,0 · 1084×610（scale 100%）
  - 右转 → 只开**右视角**，居中填充 418,0 · 1084×610（scale 100%）
  - **双闪 / 倒档 → 左视角 + 右视角并排**：scale = 1920/(2×1084) ≈ 0.8856，各 960×540，
    X 分别为 **0 / 960**，Y 同为 **35**（垂直居中，正好并排铺满可视区宽度）
- 设置页照旧显示"统一基准 1084×610"，X/Y 默认 418 / 0。

### 8.4 多事件同时出现的取用顺序

沿用 evs-probe 已实车验证的规则：**倒档 > 双闪 > 左右同打 > 单侧转向**；松开后 2s 防抖再隐藏。

### 8.5 遮挡处理：**不自动避让，由用户自行设置**

evs-probe 的 `docs/15` 默认摆位（左 42,70 / 右 1042,70，各 836×470）是它自己独占整块仪表时算的，
接进 DiPlay 后左视角会盖住 CarPlay 转向卡、右视角会盖住 ETA 卡。

**用户已明确：这部分不处理**——不检测 CarPlay 卡片位置、不做自动避让，
由用户用「位置 X/Y + 缩放」自己避让（取景窗 / 仅导航 / 整机镜像 / 原车高德都同理）。
因此默认值保持 evs-probe 原值即可，设置页给一行说明「遮挡请用位置与缩放自行避让」。
这样实现也最简单：overlay 只按用户给的矩形画，不关心底下是什么。

### 8.6 效果图（v2：无预览、保存即应用）

| 图 | 内容 | 文件 |
|---|---|---|
| 1 | 设置页「补盲」：事件下拉（4 项）+ 4 视角配置行（开关/X/Y/缩放）+ 恢复默认/保存并应用 | `docs/mockups/blindspot-1-settings.png` |
| 2 | 仪表运行效果：CarPlay 导航 + 左视角 overlay；遮挡由用户自行避让 | `docs/mockups/blindspot-2-cluster.png` |
| 3 | 四个事件各自的默认布局 + 每个事件存什么 | `docs/mockups/blindspot-3-events.png` |

**实时应用（替代右侧预览）**：设置页不再画静态预览。保存时把该事件布局写入内存/SharedPreferences 并通知
`BlindSpotController`；如果此刻仪表正在显示该事件，overlay 立即按新位置/缩放重绘（一帧内生效）。
用户验证方式就是"打灯 → 看仪表 → 改 → 保存 → 仪表马上变"，比静态预览直观。

### 8.7 已确认（2026-11-24，无需再问）

1. 仪表上**不显示任何文字/标识**：overlay 只画视频矩形，无标签、无边框、无状态角标。
2. **前/后视角不特殊处理**：四个视角一律按同一基准、同样可开关/移动/缩放；即使四个全开、互相重叠也不管。
3. **缩放 20%–200%**，默认 100%（100% = 统一基准 500×281）。
4. 代码**不再上传 Gitee**（本地构建与本地验证为止）。
5. 「开启补盲」的说明文字：**删除**"实测不影响行车记录仪、AVM 与原生 360"一句；**新增**感谢
   「抖音 因律（Xzsirh.）提供补盲思路，少走弯路」。

### 8.8 实现状态（2026-11-24）

已落地到 DiPlay 代码（debug 包已在真机验证设置页渲染）：

| 文件 | 内容 |
|---|---|
| `common/.../evs/EvsCore.java` | 从 evs-probe 移植的 EVS binder 客户端（register/subscribe/send/1001/1002） |
| `common/.../evs/EvsCapture.kt` | 1920×1080 四宫格取流 + 双 Bitmap + 首帧看门狗 + 借名注册回退 |
| `common/.../evs/BlindSpotSettings.kt` | 4 事件 × 4 视角布局、统一基准计算、20%–200% 缩放、JSON 持久化、热更新钩子 |
| `common/.../evs/BlindSpotController.kt` | 100ms 车辆状态轮询、事件优先级 + 2s 防抖、帧分发 |
| `common/.../evs/ClusterBlindSpotView.kt` | 仪表 overlay：只按布局画可见视角，无任何文字 |
| `ClusterMapPresentation.kt` | 增加可选 `blindSpotController`，onCreate 时把 overlay 盖在最上层，dismiss 时注销 |
| `CarPlayHostActivity.kt` | onResume 开启/onPause 关闭、设置页开关热同步、三个 Presentation 创建点传入控制器 |
| `DiPlayActivity.kt` | 设置页新增「补盲」分组与页面（开关、事件下拉、4 行开关/X/Y/缩放、恢复默认/保存并应用） |
| `strings.xml`（中/英） | 全部文案 |

真机（OPPO）验证：补盲页面渲染正常、统一基准显示 500×281、默认坐标 234/16、1186/16、234/313、1186/313、缩放 20%–200%、
保存/恢复按钮齐全；EVS 取流本身需要在车机上验证。

