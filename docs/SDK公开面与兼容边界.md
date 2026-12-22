# SDK 公开面与兼容边界（C1-3 待批准草案）

状态：**兼容级别已于 2026-12-22 由 owner 决定为“仅当前候选可复现”；具体支持类型/成员清单、版本与弃用规则、失败/owner 契约仍待批准，不是生产 API 冻结，也不关闭 C1-3 或 C1。**

本文件把已有独立消费者、Apple 签名 profile 和未承诺导出面放到同一登记中。机器登记位于 [`c1-preview-api-register.json`](../fixtures/sdk/c1-preview-api-register.json)，由 [`audit_sdk_api_register.py`](../tools/audit_sdk_api_register.py) 核验；Apple 成员和类型分类仍由 [`audit_sdk_type_closure.py`](../tools/audit_sdk_type_closure.py) 核验。Android 历史 JVM 表面由 [`audit_android_jvm_surface.py`](../tools/audit_android_jvm_surface.py) 按固定描述 [`c1-f9706fde-android-jvm.json`](../fixtures/sdk/c1-f9706fde-android-jvm.json) 复算和比较。

## 1. 候选边界

当前讨论对象是 `dev.notecore.probe:0.0.0-c1` 的两个核心模块及 Apple `NoteCanvasPrototype` 框架，不是原 App、生产存储或通用宿主 UI。

- `appIntegration` 源集中的 App/实验实现不进入 `sdkCandidate` 的 AAR、sources jar 或 Apple 框架。
- 独立消费者不需要原 App 或 SQLite；这只覆盖已验证的恢复、读取、预算、编辑、输入和快照路径，不代表所有导出类型均可独立使用。
- 核心模块不得为了扩大公开面而引入 Android/UIKit、数据库、网络或 App 业务依赖。
- 当前版本号和 `probe` 坐标都是候选标识，不是发布承诺。

## 2. 分类与数量

Apple 固定 profile 源于 `f9706fde3c7068f16e2a92822770b1c583dea879`，当前 CI 要求候选头文件、58 个选定类型的 213 个成员、继承关系及全部 168 个导出类型分类逐项匹配。

| 分类 | 当前数量 | 含义 | 兼容承诺 |
|---|---:|---|---|
| Android 独立消费者 import | 16 个去重类型 | Java failure consumer 与 Kotlin recovery consumer 的精确 import 并集；均落在 Apple 选定签名闭包内 | 只是消费者实际引用类型，不等于完整成员级支持清单 |
| `selected_signature_or_value` | 58 个 Apple 类型、213 个选定成员 | 已选方法、属性、枚举值、编辑请求构造和签名依赖闭包 | 当前候选逐字防漂移；不表示每个成员都已在双端执行或语义验收 |
| `reachable_only_via_other_members` | 27 个类型 | 可从完整头文件的其他成员到达，但不在选定路径内 | 无源码或二进制兼容承诺 |
| `outside_candidate_signature_graph` | 83 个类型 | 在导出头文件中，但不属于上述签名图 | 无源码或二进制兼容承诺；当前仍可能实际导出，并非已隐藏或禁止访问 |

Android 历史基线固定 `f9706fde3c7068f16e2a92822770b1c583dea879` 的两份 AAR：canvas 为 129 个 jar class、124 个观察类型、935 个成员，shared 为 234、227、2253。这里的“成员”是 `javap -protected -s -constants` 输出的 public/protected 声明及 JVM descriptor，包含 Kotlin 生成的实现符号；它不是上述 16 个消费者 import 类型的批准成员清单，也不与 Apple 的 58 个选定成员逐一对齐。使用 JDK 17 执行 `python3 tools/audit_android_jvm_surface.py --baseline-only` 可复算基线；对本地已发布候选改用 `--current-repository <module-repository> --source-commit <完整提交>`，需要留存 JSON 时追加 `--output <路径>`。

“消费者 import”是跨平台对照标签，不是与后三项互斥的第四种 Apple 分类。登记器会拒绝新增、删除或通配 `dev.notecore` import，除非显式更新登记；新增 Android import 还必须进入 Apple 选定 profile。登记按规范化的完整 import 声明比较，Kotlin `as` 别名变化也需登记，`static` 导入则因不能直接按类型名映射而先拒绝并要求单独评审。扫描覆盖分号同行的 import，并忽略注释、普通字符串、字符和 Kotlin/Java 多行文本中的伪 import；`import` 与声明主体之间直接换行等未支持形式会显式失败，而不是静默忽略。它不是完整 Java/Kotlin 编译器或成员解析器。该限制是评审触发器，不是自动批准。

## 3. 双端兼容策略草案

### 3.1 当前候选

1. 只对**同一源码提交、同一候选产物和同一已验证消费者路径**声明可复现性。
2. Apple 选定头文件的任何成员、继承、类型分类或头文件摘要变化都会使 CI 失败；更新固定 profile 必须同时说明原因并重新运行独立消费者。
3. Android 已能复算 `f9706fde` AAR 的成员级历史表面并输出新增、删除和声明变化；相对 `221953b6` 的观察结果为 0 个删除类型、2 个新增类型、5 个类型有成员或声明变化、0 个删除成员、21 个新增观察成员（已有类型新增 10 个，新增类型携带 11 个），且当前表面与 2026-12-10 已审查候选一致。该比较只作历史评审证据，**不是**批准的支持清单或完整二进制 ABI 基线，也不覆盖 Kotlin metadata、泛型 Signature、注解、空值、语义及跨版本二进制替换。
4. 历史 `recovery-consumer.jar` 在当前 AAR 上恢复成功，只是一个旧二进制消费者兼容点，不能推广为所有类、方法或 Kotlin 语言特性的二进制保证。
5. Apple Swift 消费者通过生成的 Objective-C 声明使用框架。现有检查不是 Swift module resilience、完整 Objective-C ABI 或旧 Apple 二进制跨版本兼容证明。

### 3.2 正式级别（2026-12-22 已决定）

2026-12-22 owner 选择 **仅当前候选可复现**：只对同一源码提交、同一候选产物和已验证消费者路径声明可复现性；不承诺下一预览版源码兼容，也不承诺旧二进制直接替换。历史 JVM 表面观察和 Apple 选定 profile 继续用于候选防漂移与评审，不提升为批准的跨版本 ABI 基线。

以下“源码兼容候选”和“源码与二进制兼容候选”仅是未来可改选的备选，不是当前承诺：

- **源码兼容候选**：只对批准的成员清单承诺下一预览版源码兼容；Android 增加成员级源码/签名检查，Apple 保持精确或基线差分检查；不承诺旧二进制直接替换。
- **源码与二进制兼容候选**：除上述检查外，Android 增加 fail-closed 的历史 AAR/JAR 基线和二进制比较，Apple 明确支持的二进制架构、selector/type encoding、Swift 编译与框架替换规则；任何删除、改签名、改空值或改变异常通道都按破坏变更处理。

无论选择哪种级别，都需要单独确定版本号、弃用窗口、Kotlin/Android 最低版本和 Apple 部署目标。不能把 Java `--release 8` 消费者编译参数解释为整个 SDK 的 Java 8 或所有 Android 版本承诺；当前 Android 库构建/验证下限为 minSdk 26、compileSdk 36，Apple 部署目标为 iOS 17.0，正式产品支持范围仍由 C1 决定。

### 3.3 变更规则

- 批准前：选定面的变化必须显式更新登记/profile，并重新执行 Android API 26、精确 iOS 17.0 或指定 Apple runtime 的独立消费者验证；不得只更新数量快照。
- 批准后：新增类型不自动进入承诺面；只有登记、消费者和失败/owner 契约共同覆盖的成员才进入支持清单。
- 隐藏或移除“未承诺”导出类型本身也可能破坏现有二进制消费者，必须作为 ABI 变更评审，不能当作无害清理。
- 传递依赖、Kotlin metadata、枚举穷尽性、异常类型、可空性、返回类型和 owner/线程前置条件都属于兼容契约，不能只比较方法名。

## 4. 失败与 owner 契约的待评审基线

以下是消费者已经使用或观察到的行为，不是已批准的任意输入安全保证：

- `DocumentBudget.validated`、文档 `read`、恢复 `read`、`openRecovery` 和编辑结果优先使用 typed result/failure；预算构造与 `copy`、旧 `decode`、快照 `encode` 仍存在异常或 `NSError` 通道。
- `pageAt`、`strokeAt` 等 `At` 查询对当前消费者使用的越界索引返回空；不带 `At` 的 `page`、`stroke`、点访问器及其他前置条件不能据此推断为任意索引安全。
- `ownerCheck` 是 owner 检查入口，不转移可变 authority。按现有 owner 矩阵，调用方应保持创建线程上的同一 owner；强停、owner 退出、热接管和恢复仍按[owner 交接与失败责任矩阵](owner交接与失败责任矩阵.md)评审。
- `retryPendingStroke`、`captureRecovery`、`retire` 和 `retireAfterRecovery` 的幂等、计费、未受理输入及资源释放语义，必须与实际产物和独立消费者逐项核对。

## 5. C1-3 剩余出口

1. owner 批准候选内正式支持类型/成员清单、版本与弃用规则；跨版本兼容级别已定为“仅当前候选可复现”。
2. Android 历史版本比较已完成；owner 已选择只承诺当前候选、不提供跨版本保证，因此不把观察面提升为批准 ABI 清单，也不因该历史比较新增跨版本删除/改签名阻断或 Kotlin metadata/完整 ABI 承诺。仍需决定候选内具体支持哪些类型/成员及相应消费者和失败契约。
3. 对 Apple 明确当前候选的源码与二进制产物边界，并将 Swift/ObjC 消费者覆盖扩大到批准清单，而非仅依赖结构 profile。
4. 完成失败通道、索引、异常/NSError、owner 存活与恢复语义的联合评审。
5. 保留签名真机、真实触笔及性能/内存等独立设备门禁，不用本登记或 CI 成功替代。

## 6. 相关证据

- [源集隔离与候选产物回执](../reports/c1-sdk-source-set-boundary-20261219/verification.json)
- [SDK CI 输入与 Git 溯源回执](../reports/c1-sdk-ci-provenance-20261219/verification.json)
- [Android API 26、Apple 与精确 iOS 17.0 云端回执](../reports/c1-sdk-ci-cloud-20261219/verification.json)
- [Android JVM 历史比较验证回执](../reports/c1-android-jvm-history-20261220/verification.json)
- [Android JVM 完整差异](../reports/c1-android-jvm-history-20261220/jvm-comparison.json)
- [Apple 固定签名 profile](../fixtures/sdk/c1-f9706fde-objc-support.json)
