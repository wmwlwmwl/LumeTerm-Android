# Changelog（Android）

本文件只记录 **Android 仓** 的变更。桌面变更见桌面仓。

发版时 GitHub Release 会从对应版本章节自动生成「更新日志」列表（结构与桌面端一致：更新日志 / 产物下载 / 安装方法）。

---

## [Unreleased]

### 计划

- （空）

---

## [0.2.3] - 2026-12-23

### 新增

- 服务器与分组支持拖拽排序，排序随同步传播

### 修复

- 修复 ed25519 私钥认证失败
- 私钥认证的服务器隐藏「复制密码」与「复制 SSH 链接」
- 修复终端安全区适配与迁移并发问题

---

## [0.2.2] - 2026-12-09

### 新增

- HTTPS 代理支持自签证书

### 修复

- 终端 URL 识别排除全角标点，避免链接多吞字符

### 变更

- 文案「复制 IP」改为「复制主机地址」
- 文案「显IP/隐IP」改为「显敏感/隐敏感」

---

## [0.2.1] - 2026-11-20

### 新增

- 服务器菜单支持复制 IP / 密码 / 端口 / SSH 链接
- 代理支持 HTTPS 协议

### 修复

- 终端链接识别不再吞掉尾部反引号与全角标点
- 修复多行粘贴偶发丢行首字符（改为逐行带间隔发送）

### 依赖

- 升级 jsch 至 2.28.7

### 工程

- 添加 GitHub issue 模板（中英双语：问题反馈 / 功能建议）

---

## [0.2.0] - 2026-09-21

### 新增

- 品牌由 Lumin SSH 更名为 **LumeTerm**：新应用名与新启动图标，applicationId 更换为 `com.wmwlwmwl.lumeterm`（商店视为新应用，老用户需卸载重装）
- 首启数据迁移指引弹窗：提示调整云同步目录（旧备份在 `/Lumin/`，新默认 `/LumeTerm/`）或改用导出文件导入，可「不再显示」

### 变更

- 备份加密格式对齐桌面端：写 `LUMETERM2:` / `.lumeterm2`，读兼容旧 `LUMIN2:` / `.lumin2`，两端互导互通
- 云同步默认目录由 `/Lumin/` 改为 `/LumeTerm/`（存量显式配置不变）

### 依赖

- 升级 Gradle Wrapper 至 9.7.1

### 工程

- 仓库引用与残留清理：README / VERSIONING / CI 产物命名与标题同步 LumeTerm

---

## [0.1.9] - 2026-09-08

### 修复

- 同步时透传 PC 端 `autoReconnect` 字段，避免安卓同步回写抹掉自动重连开关

### 依赖

- 升级 commons-net 至 3.13.0

### 工程

- CodeQL 操作版本升级至 v4

---

## [0.1.8] - 2026-08-22

### 修复

- 恢复 SSH 次级 `keyboard-interactive` 认证回退，并为交互式认证与密码认证使用独立的一次性令牌，避免不兼容及密码错误时无限重试

### 依赖

- 升级 Reorderable Android 至 3.1.0、Gradle Wrapper 至 9.7.0、JSON-java 至 20260814
- 启用 Dependabot 自动依赖更新

### 工程

- GitHub Actions 升级至 Node 24 兼容版本
- 增加 CodeQL 安全扫描与 CodeRabbit 审查配置

---

## [0.1.7] - 2026-08-14

### 修复

- 修复 SSH 密码重试时同步状态未正确更新的问题
- 修复服务器别名为空时的显示与同步
- 复制会话对话框文字颜色适配当前主题

### 变更

- 终端菜单仅在 SSH 连接成功后显示，避免未连接时误操作

---

## [0.1.6] - 2026-08-09

### 修复

- SSH shell 会话连接、关闭、写入操作统一串行化，避免连接竞态、关闭后重新挂载 channel / reader，以及并发写入交叉
- 同步时透传 PC 独有连接字段，避免覆盖终端编码等配置

### 变更

- 移除 `ai_global_settings` 同步，避免多端设置冲突

---

## [0.1.5] - 2026-08-01

### 新增

- 终端快捷键栏新增粘滞 `CTRL` 键，可通过软键盘发送 `Ctrl` 组合键

### 修复

- 终端尺寸变化时通知远端 `WINCH`，避免 `nano` 等全屏程序在输入法弹收、改字号或旋屏后显示内容丢失

---

## [0.1.4] - 2026-07-31

### 修复

- AI 全局设置同步时保留最新时间戳，避免较旧设置覆盖较新设置

---

## [0.1.3] - 2026-07-26

### 新增

- 支持旧版 `ssh-rsa` 主机密钥兼容（按服务器开关透传 `allowLegacySshRsa`）

### 修复

- SSH / 对话框内存泄漏：挂后台 detachUi；原生 Dialog 在页面 dispose 时关闭；Host Key / 同步信任确认 complete 防挂死
- 连接竞态：pageAlive + stateRef，避免孤儿 JSch / reader
- 共享 OkHttpClient；终端 postDelayed / Dialog 清理
- 后台会话最多 5 个，超限拒绝并提示

---

## [0.1.2] - 2026-07-23

### 新增

- 终端断开后按回车（或发送栏发送）自动重连，行为对齐桌面端
- 启动发现新版本时弹窗提示，结果缓存后关于页可直接下载

### 修复

- 重连成功后偶发 ConcurrentModificationException 导致会话被关掉、欢迎语打印两次
- 重连连按防抖，避免多次 retry 撞车
- 远程同步目录缺失时提示忽略 / 重试 / 重新创建并上传本地数据；空远程不再误删本地服务器

### 变更

- 同步导入与云端备份仅支持明文 JSON 与 LUMIN2；移除旧版 `.enc` 兼容，格式错误不再误弹密码框

---

## [0.1.1] - 2026-07-21

### 新增

- 服务器克隆（id 置空预填）与 host+port+username 去重
- 终端识别 http(s) 链接：下划线高亮、复制 / 打开
- 应用日志（AppLog）：开关、大小 / 轮转、分享合并 prev、清空

### 修复

- 同步：规范化连接序列化与业务比较，消除与 PC 乒乓上传
- 选择文本布局：近全宽、字号略缩、底边留白；打开在最新、不跟 live 刷新
- 未就绪 / 连接中忽略终端点击，避免误弹输入法
- 终端链接：换行 URL 完整识别；宽字符列对齐与触控命中；shell 分隔符不粘进 URL
- 连接稳定：生命周期不依赖 terminal 重组；timeout=0 / keepalive；关闭连上后远程 WINCH
- 断开提示改代码侧 `\r\n` + 红字；字号去掉错误截断
- 输入栏多行与行尾留白

### 重构

- `sendToShell` 统一发送路径；`connectionIdentityKey` 统一保存 / 导入 / 同步去重
- 删除未用状态与死代码

### 说明

- 同步字段归一后与桌面主线互通更稳；无编辑时跨端打开应 skip 上传

---

## [0.1.0] - 2026-07-19

### 新增

- SSH 终端、服务器分组、凭据 / 快捷命令 / 代理
- 深色 / 浅色 / 跟随系统
- 云同步与导入导出（WebDAV / R2 / FTP / SFTP）
- 品牌显示名：Lumin SSH；关于页双仓说明
- GitHub Actions 自动打包与 Release 说明（对齐桌面结构）

### 说明

- 首个独立仓库发版基线
- 与桌面端同步互通以实际桌面主线为准
- 本端版本与桌面分开发版

---

[Unreleased]: https://github.com/wmwlwmwl/LumeTerm-Android/compare/android-v0.2.0...HEAD
[0.2.0]: https://github.com/wmwlwmwl/LumeTerm-Android/releases/tag/android-v0.2.0
[0.1.9]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.9
[0.1.8]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.8
[0.1.7]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.7
[0.1.6]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.6
[0.1.5]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.5
[0.1.4]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.4
[0.1.3]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.3
[0.1.2]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.2
[0.1.1]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.1
[0.1.0]: https://github.com/wmwlwmwl/Lumin-SSH-Android/releases/tag/android-v0.1.0
