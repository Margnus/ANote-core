# A08 Apple 普通 App 重开证据核验（2026-12-22）

本目录固定 `c1f77d705f099ae1e135e97592ab81d691e8030b` 两次托管 ordinary-app 运行的关键证据，不重新派发模拟器：

| 平台 | 运行 / job | Artifact | 运行时 |
|---|---|---|---|
| iPhone | [51044888131 / 157616737829](https://github.com/Margnus/ANote-core/actions/runs/51044888131/job/157616737829)，attempt 2 | `17542042970`，ZIP SHA-256 `f26f2a595fa8b86bfefa93d8c89c8f0025fa37cded23556652aecaeaaa9d3696` | iOS 17.0 |
| iPad | [51044893955 / 157602067739](https://github.com/Margnus/ANote-core/actions/runs/51044893955/job/157602067739) | `17541852446`，ZIP SHA-256 `7218dc386275c70b5ac013ff0e5b0496088dfe45863a0bbf77fa94a9ec9fd096` | iPadOS 18.5 |

每个平台子目录保留源 `report.json`、Xcode `ui-summary.json`、`ui-tests.json` 和最终 `ordinary-ui-note.ncp`。源 report 的 `evidence_sha256` 绑定上述三个证据文件；`PreviewJourneyUITests.swift` 固定验收候选版本，SHA-256 为 `c50e582e90f5ad8251a8f7e358fed6487155f6ef23afc279f560f9f6c27e0961`。

## 复现

```bash
PYTHONDONTWRITEBYTECODE=1 python3 tools/verify_a08_apple_reopen.py
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s ci -p 'test_a08_apple_reopen.py' -v
```

校验器检查运行、候选、设备版本、UI 测试结果、旅程动作顺序、源码与证据哈希，并独立解析 NCP 的文档、页、笔画、样本和 END 行。负例覆盖缺样本、未知页 layer、END 后多余行及缺少重开动作。

## 结论边界

两端均为 3/3 ordinary UI 测试通过；A08 对应旅程完成新建改名、两页书写、切页、HOME 后台/前台、保存、返回列表再次打开、正常终止和重新启动，并在重开后断言第 1/2 页分别为 2/1 笔。最终 NCP 均为 revision 11、2 页、3 笔，iOS 17 保留 51 个采样点，iPadOS 18.5 保留 99 个采样点。

这不是终止前后原始 checkpoint 的字节级相等证明：测试在终止前没有单独计算并归档 checkpoint 哈希。不同模拟手势的坐标和采样数也不要求跨设备一致。因此本包只核销“已有 Apple 证据的独立核验”，不关闭 A08 父卡，不覆盖写入中强杀/崩溃、真机、Pencil、性能、完整 S2、生产 SQLite、PDF 覆盖导出或 C1。Android 证据仍引用 `reports/a08-android-reopen-20261220/verification.json`，本轮未重跑。
