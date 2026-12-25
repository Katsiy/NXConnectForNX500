# NX500 Reframe 极简伴侣包（Minimal Companion Pack）

面向已刷 **NX500 Reframe** 固件的用户，在不触碰 Reframe 原生菜单、11 档 LUT、2.5K 录像、主体识别对焦与 8181 无线相簿的前提下，为 **NXConnect** 解锁完整高速遥控与传图体验。

## 包含组件（仅 4 项，零界面侵入）

- **dropbear**（SSH 端口 `22`）：供 App 一键升级/回滚后台服务与免插卡维护。
- **nx-remote-controller-daemon v2**（HTTP 端口 `80`）：20fps NEON MJPEG 取景、按键遥控、OSD 镜像、SSE 拍照实时传图、`.SRW` RAW 零解码预览、自定义快门声 HTTP 接口。
- **nx-hist**：实时亮度直方图叠加（按需开关）。
- **nx-eshutter-sound**：有声电子快门，支持 `/mnt/mmc/nx-ks/shutter.{ogg,wav}` 自定义快门声覆盖。

## 零冲突保证

- 不修改 Reframe 强校验的任何无线/系统文件（`/usr/bin/wlan.sh`、`connmand`、`net-config`、`di-camera-app`、`st` 等）。
- 不安装 `keyscan`、`mod_gui`、`lut.sh`、`filmlab` 或 `telnetd`，不占用 8181 端口。
- 若检测到机身已安装完整版 **Metol**（存在 `/opt/usr/nx-ks/keyscan` 或 `lut.sh`），安装脚本会自动安全中止，避免覆盖 Metol 配置。

## 安装步骤

1. 将压缩包内根目录的 `info.tg`、`nx_cs.adj`、`install-companion.sh` 和 `reframe-companion/` 文件夹解压到 SD 卡根目录。
2. 插入 NX500 并开机，相机会自动完成安装、清理 SD 卡根触发文件并自动重启（日志位于 `/mnt/mmc/nx-ks/companion-install.log`）。
3. 重启后连接相机 Wi-Fi，打开 **NXConnect** 即可自动识别为「Reframe + 伴侣包」模式。

## 卸载步骤

- **方式 A（SD 卡一键卸载）**：将压缩包内 `uninstall/` 目录里的 3 个文件（`info.tg`、`nx_cs.adj`、`uninstall-companion.sh`）拷到 SD 卡根目录，插卡开机即可自动恢复原厂 `/usr/sbin/bluetoothd`、清理 `/opt/usr/nx-ks` 并重启。
- **方式 B（SSH 卸载）**：`ssh root@<相机IP> /opt/usr/nx-ks/uninstall-companion.sh`。

> 卸载仅清理机内 `/opt/usr/nx-ks` 与恢复 `/usr/sbin/bluetoothd`；SD 卡上的状态与自定义音效文件 `/mnt/mmc/nx-ks/{eshutter_sound.on,hist.on,shutter.*}` 会被保留，如需彻底清除可手动删除。
