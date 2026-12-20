# MusicClock 1.1.2 Debug Preview

> 本版本使用 debug 签名，适合内部测试与直接侧载。
> `1.1.2` 集中修复过期闹钟补响，并加入按闹钟独立配置的响铃行为与提示方式。

## 直接下载

- APK：[MusicClock-1.1.2-debug.apk](https://github.com/hzyyyun/misciclock2235/releases/download/v1.1.2-debug/MusicClock-1.1.2-debug.apk)
- Release 页面：[v1.1.2-debug](https://github.com/hzyyyun/misciclock2235/releases/tag/v1.1.2-debug)

## 本次更新

- 修复闹钟错过触发时间后，重新打开应用时逐个补响的问题。
- 应用恢复时只清理超过宽限期的陈旧实例，不再重新注册过去时间。
- 每个闹钟可独立选择默认输出、仅耳机或静音，并单独控制震动。
- 仅耳机模式不会在耳机缺失时改走扬声器，支持响铃期间耳机连接状态变化。
- 每个闹钟可选择高优先级消息弹窗或直接进入全屏响铃页。
- 首页闹钟行和编辑页数字时间卡片会高亮当前正在响铃的对应闹钟。
- Room 数据升级到 v4，旧闹钟迁移为“默认输出 + 消息弹窗 + 保留原震动设置”。

## 文件信息

- 版本：`1.1.2` / `versionCode 4`
- 包名：`com.musicclock.alarm`
- 最低 Android：9.0 / API 28
- 目标 Android：15 / API 35
- 签名：Android debug
- APK 大小与 SHA-256：由 `v1.1.2-debug` 发布工作流构建后写入 GitHub Release 说明

## 验证范围

- 31 个 JVM/Robolectric 测试通过。
- 19 个 API 35 模拟器 connected tests 通过。
- Android Lint 通过。
- 覆盖过期闹钟不补响、按闹钟响铃策略、弹窗/全屏通知差异、活动高亮、v3→v4 migration 及既有响铃回归。

## 已知限制

- 真实蓝牙/有线耳机声道和震动硬件矩阵仍需真机回归。
- debug 签名只适合内部测试。
- 勿扰、静音、厂商电池管理和“强行停止”仍受系统策略影响。

硬件状态见 [DEVICE_TEST_REPORT.md](https://github.com/hzyyyun/misciclock2235/blob/main/docs/DEVICE_TEST_REPORT.md)。
