<div align="center">

# MyPush SDK

**MyPush 私有统一推送中心官方多语言 SDK 集合**

零 GMS 依赖的 Android 推送 SDK，以及零第三方依赖的 Go / Node.js / Python 业务服务端推送 SDK。

[![Android](https://img.shields.io/badge/Android-minSdk%2026%2B%20%7C%20Zero--GMS-3DDC84?logo=android&logoColor=white)](#android-sdk)
[![Go](https://img.shields.io/badge/Go-1.24%2B%20%7C%20Zero--Deps-00ADD8?logo=go&logoColor=white)](#go-sdk)
[![Node.js](https://img.shields.io/badge/Node.js-18%2B%20%7C%20ESM%20%2B%20TS-339933?logo=node.js&logoColor=white)](#nodejs--typescript-sdk)
[![Python](https://img.shields.io/badge/Python-3.9%2B%20%7C%20Zero--Deps-3776AB?logo=python&logoColor=white)](#python-sdk)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)

[服务端主仓库 (mypush)](https://github.com/wfu-work/mypush) · [快速开始](#-快速开始) · [安全模型](#-双凭据安全模型) · [远程发布](#-构建测试与发布)

</div>

---

## Android v0.9.0 重连与补拉

- WebSocket 握手收到 HTTP 503 或 429 时保留设备凭据。对正整数秒数的 `Retry-After`，客户端采用最多 60 秒的等待下限，再叠加最多 1 秒随机延迟，与本地指数退避取较长值。格式无效时沿用本地退避。连接持续至少 30 秒后，下一次断线才重置退避。
- 网络切换时等待 250–2,000 毫秒再连接。已安排的重试不会被连续网络回调提前。首次启动仍立即连接。
- 每次 HTTP 补拉最多 10 页，每页最多 50 条，按消息 ID 确认。若第 10 页确认后服务端仍提示有后续页，周期性 WorkManager 任务请求重试，具体调度时间由系统决定。`syncNow()` 保持单次同步语义。前台长连接可独立补齐尚未确认的消息。请按 `msg_id` 幂等处理可能重复的业务操作。

本节仅涉及 Android 客户端。服务端 v0.9.0 与此前的 v1 协议兼容，Go、Node.js 和 Python 发送端不需要同步升级。下文 Android 依赖版本对应本地源码版本，远程接入前请确认该版本已发布。

## v0.5.0 升级提示

**结构化发送和模板发送必须明确指定目标。** Go、Node.js、Python 会在联网前拒绝空标签列表、空白标识、缺省目标和广播与定向条件混用。已有代码如果依赖默认群发，请改用 `Broadcast`、`broadcast` 或明确提供以下目标。新版 SDK 自动为同步结构化请求设置 `X-MyPush-Target: explicit`。

| SDK | 定向示例 | 全员示例 |
|---|---|---|
| Go | `mypush.Target{Tags: []string{"ops"}}` | `mypush.Target{Broadcast: true}` |
| Node.js | `{ tags: ["ops"] }` | `{ broadcast: true }` |
| Python | `PushTarget(tags=["ops"])` | `PushTarget(broadcast=True)` |

Go 简易发送 `PushSimple` 未提供别名选项时保留全员语义。指定 `WithAliases` 时须提供有效别名。旧版 SDK 可能将空标签列表编码成空对象，服务端默认兼容模式仍会将其作为全员广播处理。更新调用方后，建议在 v0.5.0 服务端设置 `MYPUSH_REQUIRE_EXPLICIT_TARGET=1` 并重启，禁止同步结构化推送省略目标。

投递明细新增 `cancelled`，表示待发项因清理或撤销停止补投。已发往网络的消息仍有可能送达。广播任务状态和累计入箱数维持原有定义。

Android 以 `msg_id` 识别同一消息的重复下发。服务端去重窗口结束后，复用同一 `event_id` 的新消息可以正常送达。升级前只保存了事件 ID 的本地去重记录无法映射回消息 ID，跨版本重投未确认消息时可能再次触发一次回调。建议宿主业务按消息 ID 幂等处理。

## ✨ 核心特性

- **零 GMS、免第三方 App 的 Android 推送**：无需 Google Play 服务，也无需用户安装 ntfy 等第三方客户端，内置于业务 App 即可独立收发推送。
- **逐条确认与补发**。Android 通过 WebSocket 接收实时消息，使用 WorkManager 定时补拉。两条通道都按消息 ID 确认并去重。
- **国产 ROM 保活引导助手**：内置 `MyPushOemHelper` 与 `MyPushDiagnostics`，一键检测通知权限、电池优化与锁屏可见性，适配 vivo OriginOS / iQOO、小米 HyperOS / MIUI、华为 HarmonyOS / EMUI、OPPO / 一加 ColorOS。
- **三套零第三方依赖服务端 SDK**：Go、Node.js (ESM + TypeScript 类型定义)、Python 均仅使用语言标准库实现，体积轻量，即插即用。
- **严格双凭据权限隔离**：移动端与服务端密钥分离，避免业务发信密钥随 APK 泄露。

---

## 📦 SDK 矩阵与目录结构

```text
mypush-sdk/
├── android/                  # Android 客户端 SDK + 真机验证 Demo App
│   ├── mypush-sdk/           # com.xiaoxi.mypush:mypush-sdk (AAR 库)
│   └── sample-app/           # 独立锁屏推送真机测试示例工程
├── go/                       # Go 服务端 SDK (github.com/wfu-work/mypush-sdk/go/mypush)
├── node/                     # Node.js / TypeScript 服务端 SDK (@xiaoxi/mypush-sdk)
├── python/                   # Python 服务端 SDK (mypush-sdk)
└── Makefile                  # 统一测试、示例构建与 Android 远程发布命令
```

| 目录 | 平台 / 语言 | 角色 | 凭据 | 外部依赖 | 坐标 / 包名 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| [`android/mypush-sdk`](./android/mypush-sdk) | Android / Kotlin (`minSdk 26+`) | 终端接收与锁屏通知 | `appId` + `clientKey` | OkHttp / WorkManager / Serialization | `com.xiaoxi.mypush:mypush-sdk` |
| [`go/`](./go) | Go `1.24+` | 业务服务端推送 & Webhook 验签 | `appId` + `appSecret` | **0 第三方依赖** | `github.com/wfu-work/mypush-sdk/go/mypush` |
| [`node/`](./node) | Node.js `18+` (ESM + TS) | 业务服务端推送 & Webhook 验签 | `appId` + `appSecret` | **0 第三方依赖** | `@xiaoxi/mypush-sdk` |
| [`python/`](./python) | Python `3.9+` | 业务服务端推送 & Webhook 验签 | `appId` + `appSecret` | **0 第三方依赖** | `mypush-sdk` |

---

## 🔐 双凭据安全模型

在 [MyPush 控制台](https://github.com/wfu-work/mypush)「应用管理」中新建应用后，可获取以下三项凭据：

> [!IMPORTANT]
> - **`appId` + `clientKey` (`mpc_...`)**：**仅用于 Android 客户端 SDK**，用于设备 HMAC-SHA256 防重放握手注册与订阅消息，**没有发送推送权限**。
> - **`appId` + `appSecret` (`mps_...`)**：**仅用于业务服务端 SDK**，用于调用 `/api/v1/push` 发送消息。**切勿将 `appSecret` 硬编码或打包进 Android APK / 前端代码中。**

---

## 🚀 快速开始

### Android SDK

#### 1. 添加 Gradle 依赖

**方式 A：通过 GitHub Pages 公共 Maven 在线安装（推荐，免 Token）**

在宿主工程 `settings.gradle.kts` 中添加仓库：

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://wfu-work.github.io/mypush-sdk/maven")
    }
}
```

然后在 `app/build.gradle.kts` 中引入依赖：

```kotlin
dependencies {
    implementation("com.xiaoxi.mypush:mypush-sdk:0.9.0")
}
```

<details>
<summary>方式 B：GitHub Packages 或本地 Maven Local 安装</summary>

1. **GitHub Packages**（需配置只读 `read:packages` Token 于 `~/.gradle/gradle.properties` 的 `gpr.user` / `gpr.key`）：
   ```kotlin
   maven {
       url = uri("https://maven.pkg.github.com/wfu-work/mypush-sdk")
       credentials {
           username = providers.gradleProperty("gpr.user").orElse(providers.environmentVariable("GITHUB_ACTOR")).orNull
           password = providers.gradleProperty("gpr.key").orElse(providers.environmentVariable("GITHUB_TOKEN")).orNull
       }
   }
   ```
2. **本地 Maven Local 联调**：在本仓库执行 `make publish-android-local` 发布至 `~/.m2`，宿主工程 `settings.gradle.kts` 添加 `mavenLocal()` 即可。

</details>

#### 2. 在 `Application.onCreate()` 中初始化并启动

```kotlin
import android.app.Application
import com.xiaoxi.mypush.sdk.ConnectionState
import com.xiaoxi.mypush.sdk.KeepAliveMode
import com.xiaoxi.mypush.sdk.MyPush
import com.xiaoxi.mypush.sdk.MyPushConfig
import com.xiaoxi.mypush.sdk.MyPushListener
import com.xiaoxi.mypush.sdk.MyPushMessage

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        MyPush.init(
            context = this,
            config = MyPushConfig(
                serverUrl = "https://push.example.com",
                appId = "app_xxxx",
                clientKey = "mpc_xxxx", // 仅客户端订阅密钥，严禁填入 appSecret
                keepAliveMode = KeepAliveMode.REMOTE_MESSAGING_FGS,
                autoStartOnBoot = true,
                workManagerFallbackMinutes = 15L,
                deepLinkActivityClass = MainActivity::class.java,
            ),
            listener = object : MyPushListener {
                override fun onMessageReceived(message: MyPushMessage): Boolean {
                    // 返回 false 表示交由 SDK 自动弹出 IMPORTANCE_HIGH + VISIBILITY_PUBLIC 锁屏通知
                    // 若前台页面已自行消费该消息，可返回 true 抑制系统通知栏弹窗
                    return false
                }

                override fun onNotificationClicked(message: MyPushMessage) {
                    // 处理通知点击与 message.deepLink 路由跳转
                }

                override fun onConnectionStateChanged(state: ConnectionState) {
                    // 监听 DISCONNECTED / CONNECTING / CONNECTED 状态
                }

                override fun onRegistered(deviceId: String) {
                    // 设备首次完成 HMAC 注册后回调单设备 ID
                }
            },
        )

        MyPush.bindAlias("admin")
        MyPush.setTags(listOf("prod", "android"))
        MyPush.start()
    }
}
```

#### 3. 处理通知点击与国产 ROM 保活引导

```kotlin
import android.content.Intent
import com.xiaoxi.mypush.sdk.MyPush
import com.xiaoxi.mypush.sdk.internal.MyPushOemHelper

// 在目标 Activity 的 onCreate / onNewIntent 中解析通知点击 Intent
MyPush.handleIntent(intent)

// 检测通知权限、电池无限制与锁屏公开状态，引导用户一键设置
val report = MyPush.diagnose(context)
if (!report.batteryUnrestricted) {
    MyPushOemHelper.openBatteryOptimizationSettings(activity)
}
if (!report.notificationsEnabled || !report.lockscreenPublic) {
    MyPushOemHelper.openNotificationSettings(activity)
}
// 跳转 vivo OriginOS / 小米 / 华为 / OPPO 后台高耗电与自启动白名单页
MyPushOemHelper.openOemAutoStartSettings(activity)
```

<details>
<summary>查看 <code>MyPushConfig</code> 全部配置项</summary>

| 参数 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `serverUrl` | `String` | 必填 | MyPush 服务端地址（`http://` 或 `https://`） |
| `appId` | `String` | 必填 | 应用唯一标识 |
| `clientKey` | `String` | 必填 | 客户端专用订阅密钥（`mpc_...`） |
| `keepAliveMode` | `KeepAliveMode` | `REMOTE_MESSAGING_FGS` | `REMOTE_MESSAGING_FGS`（长连前台服务 + 补拉）或 `PULL_ONLY`（仅定时补拉） |
| `autoStartOnBoot` | `Boolean` | `true` | 开机广播自动恢复长连与补拉任务 |
| `workManagerFallbackMinutes` | `Long` | `15L` | WorkManager 兜底补拉周期（`0` 表示关闭，开启时 `>= 15` 分钟） |
| `foregroundNotificationTitle` | `String` | `"推送服务运行中"` | 常驻前台服务通知标题 |
| `foregroundNotificationText` | `String` | `"保持实时消息连接，确保锁屏及时送达"` | 常驻前台服务通知正文 |
| `defaultChannelId` | `String` | `"mypush_messages_high"` | 高优先级（`high`）消息默认通知渠道 ID |
| `defaultChannelName` | `String` | `"消息通知"` | 高优先级消息通知渠道名称 |
| `urgentChannelId` | `String` | `"mypush_messages_urgent"` | 紧急（`urgent`）消息独立高优先级通知渠道 ID |
| `urgentChannelName` | `String` | `"紧急提醒"` | 紧急消息通知渠道名称 |
| `notificationIconRes` | `Int` | `0` | 通知小图标资源 ID（为 `0` 时使用内置默认图标） |
| `deepLinkActivityClass` | `Class<out Activity>?` | `null` | 点击通知后唤起的 Activity |
| `autoShowNotification` | `Boolean` | `true` | 收到消息后是否自动弹出系统通知 |
| `normalChannelId` | `String` | `"mypush_messages_normal"` | 普通优先级（`normal`）消息通知渠道 ID |
| `normalChannelName` | `String` | `"普通通知"` | 普通优先级消息通知渠道名称 |

</details>

---

### Go SDK

#### 安装

```bash
go get github.com/wfu-work/mypush-sdk/go/mypush@latest
```

> [!TIP]
> 本仓库使用子模块 `go/go.mod`，发布 Git 标签时请使用 `go/v0.5.0` 格式以便 `go get` 精确解析版本。

#### 使用示例

```go
package main

import (
	"context"
	"log"
	"time"

	"github.com/wfu-work/mypush-sdk/go/mypush"
)

func main() {
	cli := mypush.NewClient(
		"https://push.example.com",
		"app_xxxx",
		"mps_xxxx", // 服务端专用 AppSecret
		mypush.WithTimeout(10*time.Second),
		mypush.WithMaxRetries(2),
		mypush.WithRetryBaseDelay(300*time.Millisecond),
	)

	// 1. 按别名发送推送
	resp, err := cli.PushToAlias(
		context.Background(),
		"admin",
		"构建任务已完成",
		"全部单元测试已通过，点击查看构建详情",
		mypush.PriorityHigh,
		"myapp://builds/latest",
	)
	if err != nil {
		log.Fatal(err)
	}
	log.Printf("msg_id=%s online=%d queued=%d", resp.MsgID, resp.OnlineSent, resp.QueuedCount)

	// 2. 使用服务端消息模板发送（支持 {{var}} 变量渲染与锁屏脱敏；不传 priority 时自动沿用模板优先级）
	_, err = cli.PushTemplate(
		context.Background(),
		"approval_req",
		map[string]string{"agent": "CI", "id": "42"},
		mypush.Target{Aliases: []string{"admin"}},
	)
	if err != nil {
		log.Fatal(err)
	}

	// 3. 按标签 / 广播 / 极简通道（POST /push/{appId}/{eventType}）发送
	_, _ = cli.PushToTags(context.Background(), []string{"ops", "prod"}, "磁盘预警", "使用率 92%", mypush.WithPriority(mypush.PriorityUrgent), mypush.WithTTL(1800))
	_, _ = cli.Broadcast(context.Background(), "维护公告", "今晚 23:00 例行维护", mypush.WithPriority(mypush.PriorityNormal))
	_, _ = cli.PushSimple(context.Background(), "ci.build", "CI 绿灯", "main 分支全部通过", mypush.WithAliases("admin"))

	// 4. 可选：自定义 Webhook HMAC-SHA256 验签与防重放校验（推荐 ±5 分钟窗口）
	if err := mypush.VerifyWebhookSignature(
		"whsec_xxxx",
		r.Header.Get("X-MyPush-Timestamp"),
		r.Header.Get("X-MyPush-Signature"),
		rawBody,
		mypush.DefaultWebhookMaxSkew, // 5 * time.Minute；传 0 可在离线单测中关闭时间窗口检查
	); err != nil {
		log.Printf("webhook rejected: %v", err)
	}
}
```

---

### Node.js / TypeScript SDK

要求 Node.js `>= 18`（原生 ESM + 完整 `.d.ts` 类型声明，零第三方依赖）。

#### 安装

```bash
# 直接引用本地或 Git 仓库，或发布至 npm / GitHub Packages 后安装
npm install @xiaoxi/mypush-sdk
```

#### 使用示例

```ts
import { MyPushClient, Priority, verifyWebhookSignature } from "@xiaoxi/mypush-sdk";

const cli = new MyPushClient({
  serverUrl: "https://push.example.com",
  appId: "app_xxxx",
  appSecret: "mps_xxxx",
  maxRetries: 2,
  retryBaseDelayMs: 300,
});

// 按别名 / 标签 / 广播推送
const resp = await cli.pushToAlias("admin", {
  title: "服务发布完成",
  body: "生产环境镜像已滚动升级完毕",
  priority: Priority.HIGH,
  deepLink: "myapp://deploy/latest",
  ttlSec: 3600,
});
console.log("msg_id:", resp.msg_id, "online:", resp.online_sent, "queued:", resp.queued_count);

await cli.pushToTags(["ops", "prod"], { title: "CPU 告警", body: "负载超过 90%", priority: Priority.URGENT });
await cli.broadcast({ title: "系统公告", body: "维护已完成", priority: Priority.NORMAL });

// 按服务端模板推送（不指定 priority 时保留服务端模板配置的优先级）
await cli.pushTemplate("session_done", { host: "MacAir" }, { tags: ["prod"] });

// 可选：自定义 Webhook HMAC-SHA256 验签（默认校验 ±300s 防重放窗口，传 0 可关闭窗口校验）
const ok = verifyWebhookSignature(
  process.env.WEBHOOK_SECRET!,
  req.headers["x-mypush-timestamp"] as string,
  rawBody,
  req.headers["x-mypush-signature"] as string,
  300,
);
```

---

### Python SDK

要求 Python `>= 3.9`（仅使用标准库 `urllib` / `hmac` / `dataclasses`，零第三方依赖）。

#### 安装

```bash
# 直接通过 Git 子目录在线安装
pip install "git+https://github.com/wfu-work/mypush-sdk.git#subdirectory=python"

# 或本地可编辑安装
pip install -e ./python
```

#### 使用示例

```python
from mypush import MyPushClient, Priority, PushTarget, verify_webhook_signature

cli = MyPushClient(
    server_url="https://push.example.com",
    app_id="app_xxxx",
    app_secret="mps_xxxx",
    max_retries=2,
    retry_base_delay=0.3,
)

# 按别名 / 标签 / 广播推送
resp = cli.push_to_alias(
    alias="admin",
    title="训练任务已完成",
    body="模型评估指标已达标，点击查看报告",
    priority=Priority.HIGH,
    deep_link="myapp://jobs/latest",
    ttl_sec=3600,
)
print(f"msg_id={resp.msg_id} online={resp.online_sent} queued={resp.queued_count}")

cli.push_to_tags(["ops", "prod"], "GPU 告警", "显存占用 96%", priority=Priority.URGENT)
cli.broadcast("维护公告", "今晚 23:00 升级", priority=Priority.NORMAL)

# 按服务端模板推送（priority 默认为 None，不覆盖服务端模板配置的优先级）
cli.push_template(
    template_code="job_done",
    vars={"job": "nightly-eval"},
    target=PushTarget(aliases=["admin"]),
)

# 可选：自定义 Webhook HMAC-SHA256 验签（默认校验 ±300s 防重放窗口，max_skew_sec=0 可关闭窗口校验）
ok = verify_webhook_signature(
    secret="whsec_xxxx",
    timestamp=headers["X-MyPush-Timestamp"],
    raw_body=raw_body,
    signature_header=headers["X-MyPush-Signature"],
    max_skew_sec=300,
)
```

---

## v0.4 异步广播

需要 v0.4 服务端。现有 `Broadcast` 或 `broadcast` 保持同步语义。新方法返回持久化的 `BroadcastJob`，以 `msg_id` 查进度和明细。如服务端暂未升级，异步调用会报错，SDK 不会自动改用同步发送。Android 使用原有设备接收协议，无需访问任务管理接口。

| 操作 | Go | Node.js / TypeScript | Python |
|---|---|---|---|
| 提交全员任务 | `BroadcastAsync` | `broadcastAsync` | `broadcast_async` |
| 自定义模板或完整请求 | `SubmitBroadcast` | `submitBroadcast` | `submit_broadcast` |
| 查进度 | `GetBroadcast` | `getBroadcast` | `get_broadcast` |
| 继续未过期的失败任务 | `RetryBroadcast` | `retryBroadcast` | `retry_broadcast` |

```go
job, err := client.BroadcastAsync(ctx, "巡检完成", "报告已生成", mypush.WithEventID("report-42"))
if err != nil { return err }
progress, err := client.GetBroadcast(ctx, job.MsgID)
if err != nil { return err }
fmt.Println(progress.Status, progress.EnqueuedCount, progress.SkippedCount)
```

```js
const job = await client.broadcastAsync({
  title: "巡检完成", body: "报告已生成", eventId: "report-42"
});
const progress = await client.getBroadcast(job.msg_id);
console.log(progress.status, progress.enqueued_count, progress.skipped_count);
```

```python
import time

job = client.broadcast_async("巡检完成", "报告已生成", event_id="report-42")
deadline = time.monotonic() + 60
while job.status in ("queued", "running", "retrying") and time.monotonic() < deadline:
    time.sleep(2)
    job = client.get_broadcast(job.msg_id)
print(job.msg_id, job.status, job.enqueued_count, job.skipped_count)
```

- 完整请求使用 `{"template_code":"report","vars":{"id":"42"},"target":{"broadcast":true}}`。请勿附带别名、设备 ID 或标签。
- HTTP 202 表示任务已持久化。`matched_count` 是提交时的设备数，`enqueued_count` 是已入箱数，`skipped_count` 是跳过数。`completed` 表示入箱处理完毕，设备确认状态请通过下方分页接口查看。`expired` 表示剩余设备超过 TTL。`failed` 时检查 `last_error`，修复后使用原 `msg_id` 重试。
- SDK 自动重试会沿用事件 ID。跨调用或进程重启请复用业务 `event_id`，并保存 `msg_id`。异步去重时长取服务端去重窗口与消息 TTL 中较长者。同一窗口内将同一事件 ID 用于同步和异步发送会收到 HTTP 409。中途停止查询不会取消服务端任务。

## v0.3 推送汇总与设备明细分页

**先升级服务端。** Go、Node.js 和 Python 默认携带 `X-MyPush-Response: summary`，推送结果保留消息 ID 和计数，省去内联设备列表。业务代码请用 `matched_count` 判断命中设备数。需要查看当前状态时，使用首次受理或幂等重试返回的 `msg_id` 分页读取。Android 端无需业务密钥或这组查询接口。

| SDK | 读取一页 | 保留旧版内联明细的客户端选项 |
|---|---|---|
| Go | `client.ListDeliveries(ctx, resp.MsgID, cursor, 50)` | `mypush.WithInlineDeliveries(true)` |
| Node.js / TypeScript | `await client.listDeliveries(resp.msg_id, { cursor, limit: 50 })` | `inlineDeliveries: true` |
| Python | `client.list_deliveries(resp.msg_id, cursor=cursor, limit=50)` | `inline_deliveries=True` |

`GET /api/v1/push/{msg_id}/deliveries` 每页 1–200 条，默认 50。Go 传 0 也使用默认值。游标从空字符串开始，下一页使用 `next_cursor`（Go 为 `NextCursor`）。字段为空或缺省时结束。每页按投递 ID 排序，仅返回当前应用保留的设备投递，排除 Webhook 与去重审计。ACK 可能在翻页期间改变状态。旧服务端会忽略汇总请求头，仍可发送，分页查询需 v0.3 服务端。

```python
receipt = client.broadcast("巡检完成", "报告已生成", event_id="report-42")
cursor = ""
while True:
    page = client.list_deliveries(receipt.msg_id, cursor=cursor)
    for item in page.deliveries:
        print(item.device_id, item.status)
    cursor = page.next_cursor
    if not cursor:
        break
```

Go 对单次响应保留 16 MiB 读取上限。大正文导致明细页超限时，减小 `limit` 并用同一个游标重读该页，无需重新发送推送。

## 🛡️ 服务端 SDK 重试、限流与 Webhook 防重放说明

### 自动重试与 `Retry-After` 支持

Go / Node.js / Python 三套服务端 SDK 均内置指数退避重试机制：

- **触发条件**：仅对 `HTTP 429 Too Many Requests`、`HTTP 5xx` 与瞬时网络异常自动重试；`HTTP 400 / 401 / 403 / 404` 等客户端错误立即返回不重试。
- **默认配置**：默认最多重试 `2` 次（共 `3` 次尝试），基础退避间隔 `300ms`（指数递增 `300ms -> 600ms`）。可通过 Go `WithMaxRetries` / `WithRetryBaseDelay`、Node `maxRetries` / `retryBaseDelayMs`、Python `max_retries` / `retry_base_delay` 自定义（设为 `0` 可关闭重试）。
- **`Retry-After` 优先**：当服务端返回 `429` 或 `503` 并携带 `Retry-After` 响应头（支持秒数与 RFC 9110 HTTP-date 格式）时，SDK 自动按响应头建议时长等待后再重试；Go SDK 在等待期间实时响应 `ctx.Done()` 取消信号。
- **v0.2 发送幂等**。Go、Node.js、Python 每次调用时会为缺省或空白的 `event_id` 生成一个 ID，自动重试沿用同一个值。Go 简易接口使用 `X-Event-Id`。跨调用或跨进程重试需由业务方传入相同的稳定 ID。服务端默认去重 24 小时，窗口内同一应用与事件 ID 以首次受理的内容为准。重复请求返回原始 `msg_id` 和受理汇总。
- **Android 升级**。建议先升级服务端，再更新 SDK。v0.2 按 ID 确认，补拉和重连从未确认消息开始，已见最大序号只用于诊断。重复收到的事件仍会回 ACK，本地去重窗口为 24 小时，最多记录 1,000 个事件。ACK 表示 SDK 收到消息，系统通知能否展示还受权限和宿主应用行为影响。
- **Go 响应大小**。推送成功响应最多读取 16 MiB，超过时返回包含成功状态码的明确错误。业务方需核对投递结果，重试时使用相同事件 ID。

### Webhook HMAC-SHA256 验签与时间窗口（`maxSkew`）

服务端派发自定义 Webhook 时附带 `X-MyPush-Timestamp`（Unix 秒级时间戳）与 `X-MyPush-Signature`（`sha256=<hex>`，签名原文为 `<timestamp>.<rawBody>`）：

| SDK | 验签函数 | 防重放时间窗口参数 | 默认值 | 关闭窗口校验 |
| :--- | :--- | :--- | :--- | :--- |
| Go | `mypush.VerifyWebhookSignature(secret, timestamp, signature, rawBody, maxSkew)` | `maxSkew time.Duration` | 推荐 `mypush.DefaultWebhookMaxSkew`（`5m`） | `<= 0` |
| Node.js | `verifyWebhookSignature(secret, timestamp, rawBody, signatureHeader, maxSkewSec)` | `maxSkewSec?: number` | `300`（±5 分钟） | `0` |
| Python | `verify_webhook_signature(secret, timestamp, raw_body, signature_header, max_skew_sec=300)` | `max_skew_sec: int` | `300`（±5 分钟） | `0` |

启用时间窗口后，超过当前时间 `±maxSkew` 的过期或未来时间戳会被直接拒绝，防止历史请求重放攻击；单元测试中可传入 `0` 以验证固定夹具签名。

---

## 🛠️ 构建、测试与发布

仓库根目录提供了统一的 [`Makefile`](./Makefile)：

```bash
# 运行 Go / Node.js / Python 全部单元测试
make gate

# 运行 Android SDK 单元测试并打包 release AAR
make test-android

# 运行全部 4 套 SDK 测试（Go + Node + Python + Android）
make test-all

# 构建独立 Android Demo App（用于真机锁屏推送与保活实测）
make build-sample

# 一键编译并发布 Android SDK 至 GitHub Pages 免 Token 公共 Maven（gh-pages 分支）
make publish-android-pages SDK_VERSION=0.9.0

# 发布 Android SDK 到本机 ~/.m2（Maven Local）
make publish-android-local

# 仅导出 Android SDK 静态 Maven 仓库至 android/mypush-sdk/build/maven-repo
make publish-android-static

# 发布 Android SDK 到 GitHub Packages（需配置 GITHUB_ACTOR 与 GITHUB_TOKEN，或推送 v* 标签由 Actions 自动发布）
GITHUB_ACTOR=wfu-work GITHUB_TOKEN=ghp_xxx make publish-android-github SDK_VERSION=0.9.0
```

> [!TIP]
> 也可以在 `~/.gradle/gradle.properties` 中持久化配置 `gpr.user=wfu-work` 与 `gpr.key=ghp_xxx`（需包含 `write:packages` / `read:packages` 权限），后续直接执行 `make publish-android-github` 即可发布。

---

## 🔗 相关项目与协议

- **[`wfu-work/mypush`](https://github.com/wfu-work/mypush)**：MyPush 私有统一推送中心服务端（零 CGO Go + SQLite WAL + WebSocket Hub）与双端管理控制台（macOS 原生桌面端 + 内嵌 WebGL2 控制台）。
- **开源协议**：本项目基于 [MIT License](./LICENSE) 开源。
