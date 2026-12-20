# SDK 公开面与兼容边界（C1-3 待批准草案）

状态：**草案，尚未经过 owner/失败契约联合评审，不是生产 API 冻结，也不关闭 C1-3 或 C1。**

本文件把已有独立消费者、Apple 签名 profile 和未承诺导出面放到同一登记中。机器登记位于 [`c1-preview-api-register.json`](../fixtures/sdk/c1-preview-api-register.json)，由 [`audit_sdk_api_register.py`](../tools/audit_sdk_api_register.py) 核验；Apple 成员和类型分类仍由 [`audit_sdk_type_closure.py`](../tools/audit_sdk_type_closure.py) 核验。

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
| Android 消费者 JVM 成员基线 | 2 个消费者、3 个探针、21 个直接 owner 类头、58 个去重直接引用 | Java 当前 55 个、Kotlin 当前 20 个、历史二进制 20 个；逐项绑定直接 owner 类头、成员名、JVM 描述符、`javap` 可见声明及消费者 class 字节 SHA-256 | 只防止当前候选的这些直接引用、直接 owner 及已命名外部类链可见性漂移；不是全量导出清单、本地/匿名 enclosing-method 链、Kotlin metadata、空值或跨版本 ABI 承诺 |
| `selected_signature_or_value` | 58 个 Apple 类型、213 个选定成员 | 已选方法、属性、枚举值、编辑请求构造和签名依赖闭包 | 当前候选逐字防漂移；不表示每个成员都已在双端执行或语义验收 |
| `reachable_only_via_other_members` | 27 个类型 | 可从完整头文件的其他成员到达，但不在选定路径内 | 无源码或二进制兼容承诺 |
| `outside_candidate_signature_graph` | 83 个类型 | 在导出头文件中，但不属于上述签名图 | 无源码或二进制兼容承诺；当前仍可能实际导出，并非已隐藏或禁止访问 |

“消费者 import”是跨平台对照标签，不是与后三项互斥的第四种 Apple 分类。登记器会拒绝新增、删除或通配 `dev.notecore` import，除非显式更新登记；新增 Android import 还必须进入 Apple 选定 profile。登记按规范化的完整 import 声明比较，Kotlin `as` 别名变化也需登记，`static` 导入则因不能直接按类型名映射而先拒绝并要求单独评审。扫描覆盖分号同行的 import，并忽略注释、普通字符串、字符和 Kotlin/Java 多行文本中的伪 import；`import` 与声明主体之间直接换行等未支持形式会显式失败，而不是静默忽略。它不是完整 Java/Kotlin 编译器或成员解析器。该限制是评审触发器，不是自动批准。

Android 另有独立的[消费者 JVM 成员 profile](../fixtures/sdk/c1-android-jvm-member-profile.json)。显式探针契约固定 3 个 ID、2 个消费者、来源路径、类集合及逐类 class 字节 SHA-256，候选入口和独立 CLI 均要求完整 classpath key 集，不能通过删除当前或历史 Kotlin 探针缩小范围；审计器核对每个探针目录或 jar 的全部消费者类必须与 `class_names` 完全一致，拒绝同一探针的多个 classpath 条目出现重复同名消费者类，并在调用 `javap` 前核对真实 class 字节摘要；SDK 与其他 `extra_classpath` 的重复类扫描不在这一范围内。随后读取当前 Java 类、Kotlin 当前 consumer jar 和历史 `recovery-consumer.jar` 的 `javap -v -p` 代码及常量池输出，只保留 owner 属于当前候选 AAR 的直接字段、方法、接口方法和构造器引用（含方法句柄）。采集器还检查每个 owner 的类属性，根据 `InnerClasses` 中精确匹配的内部类关系递归解析命名外部类，不用类名中的 `$` 猜测是否存在关系，并单独固定不在直接 owner 集合中的外部类头。每个外部类必须先存在于本次候选 jar 的类集合中，不能由 `extra_classpath` 的同名类代替；带 `EnclosingMethod` 的本地/匿名类，以及含 `$` 但缺少命名外部类关系的类，均显式失败并要求评审。引用集合变化、消费者新增匿名/lambda 等未登记类、class 字节变化、直接 owner 或外部类头、成员缺失、描述符或可见声明变化、profile 残留均失败；入口拒绝 `python -O`，避免优化模式移除断言。Kotlin 默认参数产生的 synthetic 构造器/`openRecovery$default` 以及枚举继承自 `java.lang.Enum` 的 `name()` 也按实际字节码记录。未被这些消费者引用的新增或未承诺导出不会因此进入支持清单；外部父类可见性链、直接父类链之外的接口默认方法、Kotlin metadata、空值、完整泛型 Signature、异常和 owner 语义仍不在该结构基线内。

2026-12-20 增加可选的历史观测模式：两份 2026-11-07 AAR 及其 `classes.jar` 必须与固定清单的 SHA-256 完全一致，才对同一 58 个引用和 22 个 owner 类头做差分。结果为 52 项声明一致、3 项仅新增 `throws` 子句、3 项当前登记描述符不在历史 `javap -public` 闭包中，其他声明变化为 0；21 个直接 owner 和 1 个额外 outer 的类头均无变化。3 个缺失项只被当前 Java 源码探针使用，其中 `SelectPen.<init>(IDLBrushKind;)V` 在历史中有同名 `(ID)V` 构造器，另外两个是 `pageAt`/`strokeAt` 当前描述符；同名替代列表只覆盖已采集的 owner/已解析继承引用，不是全继承层次重载搜索，也不能据此推断旧消费者删成员。唯一旧二进制探针的 20 个引用中，19 项一致、默认参数 `DocumentBudget` 构造器仅多 `throws` 子句。该模式只输出 `observed-not-a-compatibility-verdict`，不把 `throws` 差异、描述符缺失或类头一致解释为链接、ART 运行时、源码或跨版本替换通过；历史清单也没有 Core 源码提交，不能做源码级归因。见[历史窄差分回执](../reports/c1-android-historical-jvm-diff-20261220/verification.json)。

## 3. 双端兼容策略草案

### 3.1 当前候选

1. 只对**同一源码提交、同一候选产物和同一已验证消费者路径**声明可复现性。
2. Apple 选定头文件的任何成员、继承、类型分类或头文件摘要变化都会使 CI 失败；更新固定 profile 必须同时说明原因并重新运行独立消费者。
3. Android 当前固定两个消费者的 import 集合、三个探针的 class 字节摘要、直接 JVM 成员引用及可见声明、21 个直接 owner 与递归命名外部类头，并验证其编译、DEX 或 JVM 恢复结果；API 26 ART 由对应云端/设备证据另行证明。class 摘要固定的是本轮观察到的编译产物，不单独证明源码到字节的可复现构建。仍**没有**全量 JVM 方法清单、Kotlin metadata 或跨版本 ABI 基线。
4. 历史 `recovery-consumer.jar` 的全部直接候选成员引用均纳入当前描述符检查，并在当前 AAR 上恢复成功；现已对该探针及整个登记闭包完成 2026-11-07 历史 AAR 的窄差分，但这仍只是一个旧二进制消费者、20 个直接引用和已登记 owner 的结构证据，不能推广为所有类、方法、未引用导出或 Kotlin 语言特性的二进制保证，也没有替代 ART 替换运行或 owner 对兼容级别的批准。
5. Apple Swift 消费者通过生成的 Objective-C 声明使用框架。现有检查不是 Swift module resilience、完整 Objective-C ABI 或旧 Apple 二进制跨版本兼容证明。

### 3.2 待 owner 选择的正式级别

建议先在 C1 评审中明确选择以下一种级别，而不是用“API 未冻结”长期代替决定：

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

1. owner 批准正式支持类型/成员清单、稳定级别、版本与弃用规则。
2. 已落实当前候选的消费者成员 JVM 签名、直接 owner 和递归命名外部类可见性基线，并在 profile 中明确 `current_candidate_only=true`、不提供跨版本保证。2026-11-07 固定 AAR 的同闭包历史差分已完成，但只覆盖上述登记范围。owner 仍需批准这一“仅当前候选”范围，或另选源码/二进制兼容级别；若承诺跨版本替换，还需扩大历史版本与 API 覆盖、增加真实替换/链接验证，并确定弃用窗口及 Kotlin metadata/空值等规则。
3. 对 Apple 明确源码与二进制边界，并将 Swift/ObjC 消费者覆盖扩大到批准清单，而非仅依赖结构 profile。
4. 完成失败通道、索引、异常/NSError、owner 存活与恢复语义的联合评审。
5. 保留签名真机、真实触笔及性能/内存等独立设备门禁，不用本登记或 CI 成功替代。

## 6. 相关证据

- [源集隔离与候选产物回执](../reports/c1-sdk-source-set-boundary-20261219/verification.json)
- [SDK CI 输入与 Git 溯源回执](../reports/c1-sdk-ci-provenance-20261219/verification.json)
- [Android API 26、Apple 与精确 iOS 17.0 云端回执](../reports/c1-sdk-ci-cloud-20261219/verification.json)
- [Apple 固定签名 profile](../fixtures/sdk/c1-f9706fde-objc-support.json)
- [Android 消费者 JVM 成员 profile](../fixtures/sdk/c1-android-jvm-member-profile.json)
- [Android 当前候选成员基线回执](../reports/c1-android-jvm-profile-20261219/verification.json)
- [Android 探针 class 字节身份回执](../reports/c1-android-probe-identity-20261220/verification.json)
- [Android 外部类可见性链回执](../reports/c1-android-enclosing-visibility-20261220/verification.json)
- [Android 2026-11-07 历史同闭包 JVM 差分回执](../reports/c1-android-historical-jvm-diff-20261220/verification.json)
