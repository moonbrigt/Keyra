# ESP32-C3 连接态 RSSI 底包

本仓库提供原生模块及构建源码。已有数据的板子切勿整板覆盖。

## 信号来源

- `keyra_rssi.read(handle)` 只在主循环调用。在读取前后，分别核实连接存在、已加密、已认证、有绑定且密钥长度至少 16 字节，身份地址一致。读取失败或数值无效时返回 None。板端另行核对已保存手机、连接代次和阈值版本。
- 数值来自当前连接的控制器读数。它可能沿用最近的数据包，不能证明收到了刚刚发出的无线数据，也无法辨别车内外。有效的微动读数可以低至 −127 dBm，车机图表和自动感应沿用 −100 到 −1 dBm 的协议范围。
- 0.6.7 的运行入口强制导入原生模块。没有模块时不能用纯脚本替换升级。旧广播分支只用于兼容早期独立调用和测试。

## 构建记录

1. 本次在独立的 Windows 临时环境内使用 MicroPython v1.29.0、ESP-IDF v5.5.2、RISC-V GCC 14.2.0 和 mpy-cross 1.29.0。编译目标为 esp32c3 的 ESP32_GENERIC_C3。工程中只增加用户 C 模块，使用 ESP-IDF 的 NimBLE 配置。Windows 临时构建环境对预处理命令长度和 QSTR 合并做了适配。
2. 使用 MicroPython 的 ports/esp32 构建流程，将 `MICROPY_BOARD` 设为 `ESP32_GENERIC_C3`，`USER_C_MODULES` 设为本目录中 `micropython.cmake` 的绝对路径。在支持该版本的 ESP-IDF 开发环境中构建，输出 micropython.bin、micropython.elf 和 partition_table/partition-table.bin。
3. 检查 ELF 中的 keyra_rssi_module、keyra_read、ble_gap_conn_rssi 和 ble_hs_hci_util_read_rssi。使用 esptool image-info 核对应用镜像的芯片、4 MB 闪存、校验和及附加哈希。运行 `python build_image.py <官方原版bin> <IDF构建目录> <新底包输出路径>`。脚本只接受指定旧底包与一致的分区表，保留原来的前 64 KiB。编译日期和环境会影响产物哈希，后续版本需重新审查并同步更新打包器的固定哈希。
