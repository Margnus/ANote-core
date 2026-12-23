# NoteCore

独立笔记 App 与通用画布工程（KMP 共享规范模型/业务/画布规则 + Android/iOS 原生 UI、输入与渲染适配）。旧 `jnotesv2cn`、`jnotesv2`、`drawpanellibv2` 保持独立，不被本工程修改。

## 入口导航

- **继续开发 / 新会话先读**：[当前开发状态](docs/当前开发状态.md)、[上线任务板](docs/上线任务板.md) 与 [Agent推进规则](docs/Agent推进规则.md)
- **冷启动验证手册**：[verify-notecore SKILL](.agents/skills/verify-notecore/SKILL.md) 与 [功能地图索引](.agents/skills/verify-notecore/features/README.md)
- **协作与验收规范**：[AI开发实施规范](docs/AI开发实施规范.md)
- **执行顺序与门禁**：[开发执行计划](docs/开发执行计划.md)、[C1未决事项](docs/C1未决事项.md)、[平台支持与验证范围](docs/平台支持与验证范围.md)
- **产品蓝图与需求账本**：[AI-Note](https://github.com/Margnus/AI-Note/blob/main/README.md)
- **历史档案与架构决策**：[进度](docs/进度.md)、[初步运行版本](docs/初步运行版本.md)、[原型 ADR-0001](docs/adr/0001-c1-reference-prototype.md)、[ADR-0020（测量优先）](docs/adr/0020-read-only-legacy-and-measurement-first.md)

## 当前状态说明

- 完整逐节点验证回执、Android 内部 SQLite 双代重开进展、PDF 分享导入、分页交互与真机/C1 门禁均以 [当前开发状态](docs/当前开发状态.md) 和 `reports/` 为准，不再在本页重复追加历史 DEV 日志。
- 旧 `DEV-022`–`DEV-034` 实验记录仍保留在 [进度](docs/进度.md) 与 Git 历史中。

## 构建与验证

验证需要 **JDK 17（含 `jlink`）** 和 **Python 3.9+**。Gradle 8.14 与 Kotlin 2.2.21 固定，`GRADLE_USER_HOME` 使用本工程 `.gradle-user-home`。

```bash
# 1. 环境与设备只读自检（推荐第一步）
python .agents/skills/verify-notecore/control_notecore.py doctor

# 2. 边界 / 可移植性 / fixture 校验
python .agents/skills/verify-notecore/control_notecore.py verify --suite core

# 3. 核心 JVM 契约测试与机器报告收集（等价于 bash ci/verify.sh）
python .agents/skills/verify-notecore/control_notecore.py verify --suite jvm

# 4. 只读审计 C1 证据绑定（不改写 reports/c1-evidence-audit.json）
python .agents/skills/verify-notecore/control_notecore.py verify --suite audit --read-only
```

- Android 调试 APK：`bash ci/package-android-preview.sh`（需 `ANDROID_HOME`）。
- iOS 模拟器包：`bash ci/package-ios-preview.sh`（需 macOS + Xcode + `-PenableAppleTargets=true`）。
- Android 候选公开面与独立消费者校验：`python3 tools/verify_android_sdk_candidate.py --image <系统镜像目录>`（先构建 `sdkCandidate=true` 的 JVM/Android Maven 产物）。
- 核心测试报告：`canvas-core/build/reports/tests/jvmTest/index.html` 与 [reports/verification.json](reports/verification.json)。

## 目录

```text
.agents/skills/verify-notecore/  # 冷启动验证 CLI 与核心功能地图
canvas-core/                     # C1 画布内核契约原型（commonMain 无平台/DB/网络依赖）
shared-core/                     # 分页文档域、delta 历史、codec、保存账本与输入批次准入
android-app/                     # Android 原生宿主与测试
ios-app/                         # iOS SwiftUI/UIKit 原生宿主与 XCTest 宿主测试
ci/                              # 本地/CI 校验与打包脚本
docs/                            # 实施规范、当前状态、任务板、ADR 与专题 PoC
fixtures/                        # 合成输入轨迹与规模笔迹配方
reports/                         # 机器验证与证据审计报告
tools/                           # 既有边界检查、测试收集与平台验证脚本（参与 SHA 校验）
```

Git 仓库：[ANote-core](https://github.com/Margnus/ANote-core)。
