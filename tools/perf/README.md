# Windows 本机回环基线

这是 Windows 桌面版与同机 Python 测试客户端之间的串行端到端测量。它不经过手机、路由器或 Wi-Fi，不能用来推算安卓实测速率。

## 运行

在可交互的 Windows 桌面、项目根目录下，使用 Python 3.11+，需要已安装 requests、pywinauto 和 pywin32。脚本只接受项目 `out/` 内已有的 HuChuan.exe 或 HuChuan-数字.数字.数字.exe。测试时可能短暂出现“仅本机测试”窗口。

```powershell
python -B tools/perf/loopback.py --smoke
python -B tools/perf/loopback.py
# 指定要对比的构建：
python -B tools/perf/loopback.py --exe "out/<构建目录>/HuChuan.exe"
# 只验证统计逻辑，不启动任何程序或传输：
python -B tools/perf/test_series.py
# 默认旧版 A 与独立候选 B，至少 5 对完整测试；不用于烟测：
python -B tools/perf/loopback.py --compare "out/transfer-reliability-20261213/HuChuan-1.6.1.exe" --pairs 5
```

- 默认基线：`out/fixes-20261213-1797144370/HuChuan.exe`。不构建也不覆盖正式版。
- 在 `.qa/perf-*` 临时目录中复制应用、生成可重复的合成数据。只启动测试副本，检查其测试标题、网卡和地址；HTTP 仅允许 127.0.0.1，禁用环境代理，不跟随重定向。配对只用本次独立窗口显示的测试码，不保存、不输出。
- 默认先双向各预热 1 MiB，然后分别测 1 × 256 MiB 和 100 × 64 KiB（每方向 6.25 MiB）。`--smoke` 则仅预热和 3 × 64 KiB。每次启动的测试目录互相独立；使用单一 HTTP 客户端串行传输。
- 计时包括每次 HTTP 请求、源文件读取、目标文件写入关闭及成功响应检查。不计生成、获取清单、Explorer 交接、预热及 SHA-256 复核。Windows 收到的文件写入副本的 `test-inbox`，客户端接收写入临时 `client-received`。使用操作系统正常缓存，无强制物理刷盘。
- 每批每方向逐项核对文件名、字节数和 SHA-256。输出中的 `manifest_hash` 是按发送顺序将各文件 SHA-256 小写十六进制拼接后再算得的 SHA-256。检查无多余输出，退出副本并清理临时目录后才打印 PASS。

## 配对回归

- `--exe` 指 A，`--compare` 指 B，同版本可先测 A/A 噪声。交错顺序为 AB、BA、AB、BA、AB……每个样本用独立测试副本、固定合成数据和预热。至少 5 对共 10 次完整运行，累计读写数 GiB，不与编译、扫描或其他负载同时进行。不要手动启动其他 `--local-test`。测速与当前 `tools/e2e/test.ps1` 在同一 Windows 会话共享独占锁，忙时立即退出；旧脚本或外部手工启动不参加此锁。
- 比较时自动在 `.qa/perf-<随机编号>.jsonl` 逐行记录 UTC、二进制摘要、配对序号、方向与批次、数据摘要、校验数量和原始耗时/速率。中途失败写 `invalid` 后退出，不拼凑有效对。异常中断时若没有最终 `complete` 也不可用。遇到构建重叠等外部干扰，保留原报告并另记作废原因，重跑整组。这类干扰不靠脚本自动判断。
- `complete.stats` 分方向与大小统计耗时和吞吐量的最小值、中位数和最大值，排除预热；`median_paired_change_pct` 为每对 (B/A − 1) × 100 的中位数。耗时负值更快、速率正值更快。任一组极差超过中位数 10% 标记 `repeat_for_variability`，需复测，PASS 只代表完整性和执行成功。
- 下载仅计请求和写入关闭，不含安卓保存到下载目录或向电脑发回“已保存”确认。真实手机测量见 [Wi-Fi 记录单](WIFI.md)。

## 2026-12-13 一次基线记录

测试客户端：Python 3.12.10，requests 2.34.2，pywinauto 0.6.9。默认基线程序 SHA-256：`2cd2ade87e0520e0aa39e8acc5efe267c35ba2126b25a940d05c2e6207584aed`。以下单次数据只用于回归参考；时间单位 ms，吞吐量单位 MiB/s。

| 合成样本 | 客户端 → Windows | Windows → 客户端 | 逐项校验 |
| --- | ---: | ---: | ---: |
| 1 × 256 MiB | 944.513 / 271.04 | 809.589 / 316.21 | 两向各 1/1 |
| 100 × 64 KiB | 517.571 / 12.08 | 278.799 / 22.42 | 两向各 100/100 |

- 大文件清单摘要：`2592a6674fa940e759e988b6dbf1f282c884ac2427340435e8b9332c9ee7e723`
- 小文件清单摘要：`0f3f9fdbc393a4567df0be963681e21723c7e4c589b202afa7716b1efe8aeb8c`
