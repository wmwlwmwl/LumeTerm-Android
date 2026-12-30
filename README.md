# LumeTerm（Android）

跨端 SSH 客户端的 **Android 移动端**。  
与桌面端数据互通（服务器、凭据、快捷命令、代理、云同步）。

| | |
|--|--|
| **产品名** | LumeTerm |
| **本仓** | Android 客户端 |
| **桌面端** | [wmwlwmwl/LumeTerm](https://github.com/wmwlwmwl/LumeTerm) |
| **当前版本** | 见 [app/build.gradle.kts](app/build.gradle.kts) 中 `versionName` |

---

## 与桌面端的关系（两个库）

| 仓库 | 内容 | 发版节奏 |
|------|------|----------|
| [LumeTerm](https://github.com/wmwlwmwl/LumeTerm) | 桌面（Windows / macOS / Linux） | 独立 |
| **本仓** | Android | 独立 |

- **PC 更新，Android 不必更新**（反之亦然）。
- 仅当 **云同步 / 备份格式** 有破坏性变更时，需在 Release 中写明配套桌面版本（例如「需桌面 ≥ 1.x」）。
- 同步协议版本见下方「同步兼容」。

---

## 功能概览

**连接与服务器**

- 服务器分组管理；服务器与分组支持长按拖拽排序，顺序随同步传播
- 凭据管理：密码、私钥（可带口令）；服务器可引用凭据或自定义认证
- 代理节点：SOCKS5 / HTTP / HTTPS（HTTPS 可跳过自签证书校验）；服务器可选代理节点或自定义代理
- 主机密钥校验：首次连接 / 密钥变更时显示 SHA-256 指纹，可「只接受本次」或「接受并保存」；可选兼容旧版 ssh-rsa 主机密钥
- 服务器搜索（匹配服务器名与分组名）、敏感信息显隐切换、克隆、复制主机/端口/密码/SSH 链接

**终端**

- 基于 Termux terminal-emulator
- 会话内工具条：两行快捷键（ESC、TAB、CTRL、ALT、方向键、Home/End、PgUp/PgDn、FN 切换 F1–F12、CTRL+C）、快捷命令、输入栏、文件管理入口
- 粘滞 CTRL / ALT 修饰键；输入栏支持多行脚本
- 长按选中文本：绿色选区与首尾手柄、复制 / 粘贴 / 全选 / 更多浮动栏；更多菜单含整个会话复制、保存 / 分享会话副本、保持屏幕常亮、清屏
- 字号可调（设置或会话内音量键）；深色 / 浅色 / 跟随系统
- 后台会话：最多 5 个会话在通知栏前台服务中保持运行
- 连接页显示 JSch 原生日志；连接失败 / 认证失败弹窗保留当前页面背景

**文件管理**

- SFTP 文件管理：本地 / 远程双栏或单栏浏览，上传、下载、新建文件 / 文件夹、重命名、删除（支持多选）、修改权限与属主属组
- 文件编辑器：语法高亮；保存前校验目标变化并保留原所有者与权限，冲突时可重新加载或覆盖
- 传输进度与取消、覆盖确认；传输 / 重命名 / 权限修改中断后保留待确认记录，下次打开时核对清理
- SFTP 主机密钥校验；断线后可重试重连；未保存密码时仅本次会话使用
- 本地文件管理需要授予所有文件访问权限

**快捷命令**

- 命令与文件夹分组，长按拖动排序；支持 `[p#1 参数名]` 参数占位（发送时提示输入）
- 可设置发送后自动回车
- 快捷命令弹窗与管理页支持搜索，可匹配文件夹路径并保留层级

**同步与数据**

- 云同步：WebDAV / R2 / FTP（含显式 FTPS）/ SFTP；自动同步、合并同步、删除墓碑、保留份数
- 可选恢复密码加密同步，写入 `.lumeterm2`（PBKDF2 + AES-GCM），读兼容旧 `.lumin2`；可从云端选择备份恢复
- 导入导出：明文 JSON 或密文 `.lumeterm2`（复用恢复密码或自定义密码）
- 旧版 Lumin SSH 数据迁移引导

**其他**

- 界面：统一安全区与底部留白，适配全面屏手势区
- 语言：简体中文 / English
- 检查更新（GitHub Releases，与桌面端分开发版）
- 诊断日志：开关、大小查看、分享、清空
- 要求 Android 8.0+（minSdk 26）

---

## 构建

要求：JDK 17、Android SDK（compileSdk 35）。

```bash
# Debug
./gradlew.bat :app:assembleDebug
# Linux / macOS / CI
./gradlew :app:assembleDebug

# Release（需自行配置签名）
./gradlew :app:assembleRelease
```

产物：

- Debug：`app/build/outputs/apk/debug/app-debug.apk`
- Release：`app/build/outputs/apk/release/app-release.apk`

### GitHub 自动打包

推送到 `main` 会跑 CI 编 debug。  
打标签并推送即可自动发 Release：

```bash
git tag -a android-v0.1.0 -m "Android 0.1.0"
git push origin android-v0.1.0
```

### 签名包

1. `keytool` 生成 `keystore/lumin-release.jks`（见 [VERSIONING.md](VERSIONING.md)）  
2. 复制 `keystore/key.properties.example` → `keystore/key.properties` 并填密码  
3. 本地：`./gradlew :app:assembleRelease`  
4. GitHub：把 jks 的 base64 与密码放进 Actions Secrets（同上文档）

**不要**把 `.jks` / `key.properties` 提交到 Git。

---

## 版本与发版

见 [VERSIONING.md](VERSIONING.md)。

简要：

- 用户可见版本：`versionName`（如 `0.1.0`）
- 商店递增：`versionCode`（每次上架 +1）
- Git 标签：`android-v0.1.0`（本仓专用，避免和桌面 tag 混淆）

---

## 同步兼容

| 项 | 说明 |
|----|------|
| 同步范围 | 服务器（含分组）、凭据、代理节点、快捷命令、AI 供应商（桌面配置透传） |
| 不含 | 终端/界面设置、文件管理器设置、AI 全局设置、图片与二进制资源 |
| 加密 | 可选恢复密码；写入 `LUMETERM2:` / `.lumeterm2`，读兼容旧 `LUMIN2:` / `.lumin2`，与桌面互通 |

破坏性变更时请同时更新本仓 Release 说明。

---

## License

见 [LICENSE](LICENSE)（**LumeTerm Android Source License 1.2**）。

| | |
|--|--|
| **可以** | 个人或组织**内部使用**（含公司内部部署与内部改造） |
| **可以** | 学习、研究、非商业**公开二开**（保留许可与署名；对外发布须**源码可得**并说明修改） |
| **不可以** | **对外商业使用**（出售、收费分发、付费托管/SaaS、外包交付客户、广告/订阅营利、作为独立竞品发布等，定义见 LICENSE 0.4） |
| **不可以** | 仅以加密/加壳/强混淆形式对外发布且不提供对应可读源码 |

**范围：** 本许可约束本仓**原创代码**；**第三方组件仍遵守其原许可证**（不得用本许可去削弱第三方已授予的权利）。

本许可为版权人自行拟定的自定义条款，不构成法律意见。涉及商业使用或法律争议时，请咨询具备资质的律师。
