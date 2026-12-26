# IslandPusher —— 小米澎湃超级岛定时推送

一套自托管的「定时上岛」系统：Docker 服务端在网页后台配置消息和定时规则，Android 客户端收到后把消息以**小米超级岛 / 焦点通知**的形式显示在状态栏（挖孔胶囊）。

> 适用：小米 / Redmi / POCO，澎湃 OS 3 或 4（焦点协议 v3 支持岛）。其它安卓品牌没有超级岛，客户端会自动退化为普通通知。

## 架构

```
┌─────────────────────┐        轮询(每 10~60s)        ┌──────────────────────┐
│ Docker 服务端        │  <──── /api/device/pull ────  │ Android 客户端        │
│  Web 后台 :18080     │  ────  register / ack ────▶   │  前台服务轮询          │
│  SQLite + 调度器      │                              │  构建 miui.focus.param│
└─────────────────────┘                              └──────────────────────┘
```

- **服务端**：Flask + SQLite + gunicorn，单容器。后台管设备/消息/任务，调度器到点把消息入队，客户端拉取后 ACK。
- **客户端**：纯 Java + 系统 API，无第三方依赖。用小米官方协议 `notification.extras["miui.focus.param"]` 发岛通知。

## 一、启动服务端

```bash
cd island-pusher
# 建议先改口令：新建 .env
cat > .env <<'EOF'
ADMIN_USER=admin
ADMIN_PASS=改成你的强密码
ISLAND_SECRET=换成一段随机字符串
EOF

docker compose up -d --build
```

打开 `http://服务器IP:18080/`，用上面的账号密码登录。

数据落在 `server/data/island.db`（已挂卷，重建容器不丢）。

## 二、装 Android 客户端

1. 把 `android/app/build/outputs/apk/release/app-release.apk` 传到手机安装。
2. 打开 App：
   - **服务端地址**填 `http://服务器IP:18080`（同一 WiFi 用内网 IP，外网用公网 IP/域名）
   - **设备 Token** 保持自动生成即可（后台会显示这台设备）
   - **轮询间隔**默认 30 秒
   - 点「保存并启动接收」
3. 点「测试上岛」验证：如果状态栏/挖孔出现胶囊通知，说明成功。
4. 若「tvAbility」显示焦点通知权限未开启，点「通知权限」按钮给本 App 打开通知/焦点通知权限。澎湃上可能叫「焦点通知」开关。
5. 客户端会自动注册到后台，后台「设备」列表能看到它（含是否支持岛、焦点协议版本）。

## 三、配置定时上岛消息

后台三步：**建消息模板 → 建任务 → （可选）立即发送测试**。

**消息模板**：标题（岛摘要主文案）、正文（展开态）、消失时间。

**任务**支持 5 种重复方式：

| 类型 | 说明 |
|---|---|
| 一次性 | 指定日期时间，到点发一次 |
| 每天 | 每天 HH:MM |
| 每周 | 每周几 HH:MM |
| 每隔 N 分钟 | 固定间隔循环 |
| Cron | 5 段 cron（分 时 日 月 周），如 `0 9 * * 1-5` 工作日早九点 |

目标设备可选「全部」或某台具体设备。每个任务都有「立即发送」按钮方便测试。

## 四、能力边界（重要）

- **消息内容**：小米官方对岛通知有准入规范，禁止营销/广告/普通聊天消息。请只用于有明确生命周期、用户主动发起的提醒（待办、喝水、专注计时、到点取件等）。滥用可能被系统限制本 App 的上岛权限。
- **并非所有消息都能上岛**：本客户端把普通通知按岛协议发出，但是否真正以岛形态展示，取决于你的澎湃版本、App 是否在小米白名单、以及用户是否给了焦点通知权限。App 内的「焦点协议 v3 / 支持超级岛」是必要条件。国行 ROM 对第三方上岛限制更严（这也是 HyperBridge 之类工具需要 Shizuku 的原因）。
- **图标/图片**：当前用文本模板 + 应用图标，最稳。小米模板库支持更多图片/进度样式，可按需扩展 `IslandNotification.java`。
- **实时性**：靠客户端轮询（10~60s 可调），不是真推送。要秒级可接入 MQTT/FCM，但国行 FCM 不可用、MQTT 要另起 broker。

## 五、目录

```
island-pusher/
├── docker-compose.yml          # 服务端编排，映射 18080
├── server/
│   ├── app.py                  # Flask 路由 + gunicorn 入口
│   ├── store.py                # SQLite 数据层
│   ├── scheduler.py            # 定时调度器（once/daily/weekly/interval/cron）
│   ├── templates/              # 登录页 + 后台页
│   ├── static/                 # 后台 CSS/JS
│   └── Dockerfile
└── android/                    # Android 客户端源码 + 已编译 APK
    └── app/build/outputs/apk/release/app-release.apk
```

## 六、默认凭据

后台默认 `admin / admin123`，**部署前务必通过 .env 修改**。
Android 签名密钥在 `android/keystore/island.jks`（口令 island2026），重新编译需保持一致否则无法覆盖安装。

## OTA 在线更新（v1.2 起）

- 管理后台新增「🚀 OTA 更新」卡片：选择 `.apk` 上传即发布，服务器自动从 `assets/ota.json` 读取 versionCode / versionName，计算 SHA256 并落库；支持删除旧版本、查看下载次数。
- 客户端接口：`GET /api/device/ota/latest` 返回最新版本信息；`GET /ota/download/<filename>` 下载 APK。
- App 端：打开 App 自动检查更新，发现新版本按钮变为「发现新版本 vX.Y，点击更新」，点击后下载 → SHA256 校验 → 调起系统安装（首次需允许“安装未知应用”）；后台服务每 3 小时也会检查一次，通过超级岛提醒新版本（同版本只提醒一次）。
- 版本元数据在 `android/app/src/main/assets/ota.json`，发版时与 `build.gradle` 的 versionCode / versionName 保持一致。
- 上传的 APK 存放在数据卷 `/data/ota`（宿主 `server/data/ota`），重建容器不丢失。

## 上岛方式（v1.3 起）

- **媒体岛（默认，推荐）**：`MediaStyle + MediaSession` 媒体通知，HyperOS 3/4 会自动渲染成灵动岛；无需小米开放平台 APP_ID 与白名单。通知渠道 `island_media`（IMPORTANCE_HIGH，静音），超时后自动 `cancel` 并释放 MediaSession。
- **官方焦点通知（需白名单）**：正确的 `miui.focus.param` 载荷（protocol=1、baseInfo、bigIslandArea 的 `imageTextInfoLeft`+`textInfo`、smallIslandArea 的 `picInfo`、`miui.focus.pics` 中的 Icon）。但国行 HyperOS 4 的 XMSF 会做 scope 鉴权，未配置 `com.xiaomi.xms.APP_ID` 且未在小米开放平台开通「小米超级岛」的应用会被静默拦截（日志 `onAuthFailed / scope mismatch -300`）。可通过设备白名单（OAID，30 天有效）联调。
- App 首页下拉框可切换；诊断区显示岛能力、焦点协议版本、焦点通知权限、APP_ID 配置状态。
- 若媒体岛仍不显示：在 设置 → 通知与状态栏 → 应用通知 → IslandPusher 中打开「通知」「悬浮通知」以及「超级岛 / HyperIsland」（不同系统版本名称不同）。
