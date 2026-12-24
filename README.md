# 真实好友（Real Friend）

微信单删好友检测工具，提供 **纯手机端独立 Android APK（无线调试通知栏配对，无需 Shizuku / 电脑）** 与 **PC 端 Python ADB 脚本** 两套方案。

> **安全说明**：检测原理为对通讯录好友依次发起极小额（默认 `0.01` 元）微信转账，到达**输入支付密码界面**即判定为「未被删除」并立即取消返回；代码中**不包含任何支付密码配置或输入逻辑**，绝不输入密码、绝不完成实际转账。

## 一、Android 客户端（推荐，脱离电脑运行）

- 下载：前往 [Releases](https://github.com/fayfoxcat/real-friend/releases/latest) 下载最新签名版 `real-friend-v*.apk`（`arm64-v8a` 精简包）。
- 核心特性：
  - **无线调试 + 通知栏下拉配对码授权**：基于 `libadb-android`（SPAKE2 + TLS 1.3 + `Conscrypt`），无需 Shizuku、无需电脑数据线；
  - **离线本地中文 OCR**：内置 Google ML Kit 中文文本识别，适配新版微信屏蔽无障碍树；
  - **全分辨率等比例自适应**：自动读取屏幕尺寸，支持不同分辨率/导航栏机型；
  - **首次检测自动读取好友总数 + 通知栏进度条与预计剩余时间**；
  - **下拉通知栏自动暂停，收起通知栏自动恢复继续检测**；
  - **微信语音/视频来电自动暂停等待**、**断点续检**、**一键复制被单删好友名称**、**内置检查更新**。

### 手机端使用步骤
1. 安装 APK 后打开 **「真实好友」**，点击 **「通知栏配对」**（允许通知权限），自动进入「开发者选项」；
2. 开启 **「无线调试」**（小米/澎湃 OS 同时开启 **「USB 调试（安全设置）」**）；
3. 点击 **「无线调试」→「使用配对码配对设备」**，保持弹窗不关，**下拉通知栏**点「输入配对码」填入 6 位数字发送，完成配对并自动连接；
4. 返回 **「真实好友」** 点击 **「开始检测」**，检测完成后可一键 **「复制单删好友名称」**。

## 二、PC 端 Python ADB 脚本

详见 [check_wechat_friends.py](check_wechat_friends.py) 与 [config.json](config.json)：
```powershell
python check_wechat_friends.py --check-adb
python check_wechat_friends.py --backend ocr --verbose
```

## 三、CI 自动打包发布（GitHub Actions）

已配置 [.github/workflows/release.yml](.github/workflows/release.yml)：每次推送形如 `v*` 的 Git Tag（例如 `git tag v1.2.4 && git push origin v1.2.4`），GitHub Actions 会自动编译、签名、校验并发布 Release APK 及 `SHA256SUMS.txt`。

如需使用固定发布签名，在仓库 `Settings → Secrets and variables → Actions` 配置以下 4 个 Secrets：
- `KEYSTORE_BASE64`：发布签名 `.jks` 文件的 Base64 编码
- `KEYSTORE_PASSWORD`：Keystore 密码
- `KEY_ALIAS`：密钥别名
- `KEY_PASSWORD`：密钥密码
