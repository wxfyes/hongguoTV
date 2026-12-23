# 红果 TV 三端协议维护与「上上游」复活备忘录

> 本文件记录 `hongguoTV` 三端共享核心（`:core`）的红果接口/签名来源、防断更保底路线图与关键架构红线，供后续任意 AI 或开发者快速接手维护。

---

## 一、红果短剧接口 / 签名三层保底供应链

当红果官方大改接口路径、参数字段或底层签名风控导致短剧无法加载/播放时，按以下优先级排查与复活（**只需改共享核心 `:core`，TV / 手机 / 电脑三端自动同步受益**）：

### 第 1 层：直接上游（最快，优先拉 diff）
- **仓库**：`upstream` → `https://github.com/N3urda/hongguoTV.git`
- **做法**：`git fetch upstream`，仅提取 `kotlin-tv/core/` 下的协议/签名/字段修复，**切勿覆盖**本仓独有的三端架构、影视点播、电视直播与国内更新通道。

### 第 2 层：「上上游」开源逆向源头（直接上游停更时的复活通道）
直接上游的底层签名算法并非原创，而是移植自以下两个活跃开源社区项目——若直接上游停更，直接去盯这两个仓的改动并翻译移植到 `:core` 即可复活：

| 本仓 `:core` 核心文件 | 上上游出处与对应路径 | 负责能力 |
| :--- | :--- | :--- |
| `kotlin-tv/core/.../Argus.kt` | **`https://github.com/ch6vip/fqapp`**<br>`rust/src/sign/{argus,simon,ladon,gorgon,protobuf}.rs` | `X-Argus` / `X-Ladon` / `X-Gorgon` 签名与 Protobuf 编码（Flutter + Rust 核心，长期高频更新） |
| `kotlin-tv/core/.../Signer.kt` | **`drpys`**（及 `ch6vip/fqapp` 同步参考） | `X-Medusa` / V5 请求签名与设备令牌生成 |
| `kotlin-tv/core/.../ContentRepository.kt`<br>`kotlin-tv/core/.../DeviceRegister.kt`<br>`kotlin-tv/core/.../MediaCrypto.kt`<br>`kotlin-tv/core/.../V5Constants.kt`<br>`kotlin-tv/core/.../VendorConstants.kt` | `N3urda/hongguoTV` & `ch6vip/fqapp` | 红果短剧接口路径、设备注册、视频流加密解密（MediaCrypto）、版本/设备常量 |

### 第 3 层：小改动自修
- 若仅为域名替换、JSON 字段名微调、播放链路/清晰度解析变化，可直接对照线上接口响应或抓包样本在 `:core` 内定位修复，并通过 `./gradlew :core:test` 回归。

---

## 二、三端现状与不可触碰的工程红线

| 端 | 模块 | 当前稳定版 | 核心红线与注意事项 |
| :--- | :--- | :--- | :--- |
| **电视 TV 端** | `:app` | `kotlin-v0.16.51` | **严禁升级 `minSdk`**（必须保持 `minSdk = 21` 兼容海信 Android 6.0 电视）；不可引入要求 `minSdk >= 24` 的 Chaquopy。海信电视跑 `.py` 源走软路由纯原生脚本 `scripts/tvbox_py_gateway.py`（iStoreOS `procd`，拒绝 Docker）。 |
| **Android 手机端** | `:mobile` | `mobile-v1.3.2` | 集成 Chaquopy 17.2.0 + Python 3.12（`minSdk = 24`），分 `arm64`（真机）与 `universal`（`arm64-v8a` + `x86_64` 模拟器）双包；9978 代理必须走 HLS MIME 自动识别与 `CONTAINER_UNSUPPORTED` 原地自愈，ExoPlayer 须保持 `setEnableDecoderFallback(true)`。 |
| **电脑桌面端** | `:desktop` | `desktop-v1.2.7` | 内置 `libvlc 3.0.21`（Windows 版内置旧版 GnuTLS 3.6），所有 `https://` 与 m3u8 媒体流必须经 `LocalVideoServer` 全链路本地 HTTP 透明代理（含宽容 TLS + 二级 m3u8 广告剔除）；`.py` 爬虫走按站点隔离的并发子进程池（`PythonSpiderRunner`），严禁退回单锁串行。 |

---

## 三、国内免外网更新通道与发布规范

- **国内首选镜像**：`https://gh-proxy.org/`（实测国内直连稳定；`ghfast.top` 曾 DNS 失效，仅作次备）。
- **本地访问 GitHub 代理**：Windows 开发机 git / API 请求走 `http://127.0.0.1:27890`。
- **三端独立发版 Tag**：
  - TV 端：`kotlin-v<x.y.z>`（检查 `update.json`）
  - 手机端：`mobile-v<x.y.z>`（检查 `mobile-latest/mobile-update.json`）
  - 桌面端：`desktop-v<x.y.z>`（检查 `desktop-latest/desktop-update.json`）
