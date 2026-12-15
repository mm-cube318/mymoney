# 我的记账（mymoney）

一个离线 Android 记账应用：界面使用 HTML/CSS/JS 实现，通过 WebView 打包为原生 APK；账目数据保存在本机 WebView 的 `localStorage` 中，不联网。

- 最新版本：**v0.2.2（versionCode 202）**
- 安装包：[outputs/我的记账.apk](outputs/我的记账.apk)
- 网页版源码：[work/我的记账.html](work/我的记账.html)

## 版本与回滚

版本号格式为 `0.2.x`，每次修改递增 `x`，并对应 Git 标签 `v0.2.x`。需要回滚时执行 `git checkout v0.2.x`。

Android 的 `versionCode` 使用 `200 + x`（例如 0.2.1 对应 201），确保新版本可以覆盖安装旧版本。

## 目录结构

- `work/我的记账.html`：网页版完整源码
- `work/app/`：Android WebView 壳工程（Java 源码、资源、图标、打包后的网页）
- `work/build.ps1`：Windows 本地打包脚本
- `work/android.jar`、`work/add_dex.py`：离线打包所需文件
- `outputs/`：最新 APK、APK 的 v4 签名文件、网页版 HTML

## 安装

直接安装 `outputs/我的记账.apk`。使用同一签名覆盖安装不会清除已有账目；卸载应用会清除本机数据，建议定期在应用内「我的 → 数据管理」导出备份。

## 构建说明

仓库不包含 Android 签名密钥 `work/app/mymoney.jks`，打包脚本里的签名密码也已改为从环境变量读取。

1. 将你自己的签名密钥放到 `work/app/mymoney.jks`。
2. 设置环境变量 `MYMONEY_KEYSTORE_PASS` 为密钥密码。
3. 根据本机环境调整 `work/build.ps1` 中的 Android 工具链、JDK、Python 路径。
4. 在 Windows PowerShell 中运行 `work/build.ps1`，产物会输出到 `outputs/我的记账.apk`。

## 主要功能

- 支出 / 收入记录，自定义分类和子分类
- 多账本管理
- 按月统计、分类排行、趋势图
- 详情常用项自动填充
- 数据导出 / 导入备份

## 数据说明

账目数据只保存在本机，应用没有联网权限。APK 升级安装时数据会保留；卸载应用或清除应用数据会丢失账目。
