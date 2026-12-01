# AgyMobile UI 预览图（ChatGPT 移动端极简风格）

以下 8 张 2× 高清预览图严格对照 `agy-mobile/app/src/main/java/com/agymobile/ui/` 的 Jetpack Compose 实现（`Theme.kt`、`AgyMobileApp.kt`、`ChatScreen.kt`、`DiffScreen.kt`、`FilesGitScreen.kt`、`PairingScreen.kt` 及相关组件）渲染生成，采用黑白灰优先的极简设计语言（浅色 `#FFFFFF`/`#F4F4F4`/`#F9F9F9`/`#0D0D0D`，深色 `#212121`/`#2F2F2F`/`#171717`/`#ECECEC`），语义色仅克制用于在线/运行/待审批与高危警告/行级 Diff。

| 预览图 | 页面与亮点 |
| --- | --- |
| [01-chat-light.png](./01-chat-light.png) | **对话工作区（浅色）**：单行顶栏 + 可点击模型药丸、三栏下划线切换、低噪参数条、软胶囊用户气泡、折叠思考/工具披露行、无边框 Markdown + 深色顶栏代码块、26dp 悬浮药丸输入框 |
| [02-chat-dark.png](./02-chat-dark.png) | **对话工作区（深色）**：`#212121` 画布、运行中全局药丸（仅活跃任务 >0 显示）、执行计划进度卡片、流式 Markdown 与高对比度圆形停止按钮 |
| [03-permission-high-risk.png](./03-permission-high-risk.png) | **高危权限审批弹窗**：克制红色高危角标、完整 Shell 命令与行级红绿 Diff 预览、显式「允许一次」与「拒绝」按钮（默认持续等待不自动超时） |
| [04-drawer-sessions.png](./04-drawer-sessions.png) | **侧边导航抽屉**：多服务器在线状态切换与快捷扫码按钮、白名单项目 Git 分支/脏文件筛选胶囊、待审批/运行中置顶会话列表与底部设置入口 |
| [05-diff-view.png](./05-diff-view.png) | **行级 Unified Diff**：未暂存/已暂存分段切换、变更文件统计条与快捷芯片、双行号槽清晰红绿行级对比 |
| [06-files-git.png](./06-files-git.png) | **文件树与 Git 面板**：左侧面包屑目录树浏览，右侧分支 ahead/behind、已暂存/未暂存改动与最近提交记录 |
| [07-qr-pairing.png](./07-qr-pairing.png) | **扫码配对页**：扫码配对 / 手动输入切换、极简四角取景框、相册导入二维码图片与 Keystore 硬件加密提示 |
| [08-model-config-sheet.png](./08-model-config-sheet.png) | **模型与运行参数弹窗**：点击顶栏模型药丸唤起，动态展示服务端返回的模型、思考强度（Low/Medium/High/Extra/Max）、执行模式与 Sandbox 状态 |
