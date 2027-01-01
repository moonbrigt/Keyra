# 随附组件

Keyra 自研源码的许可见根目录的 [LICENSE](../LICENSE)。这里的文本供核对第三方组件的许可与署名。不同组件保留各自的许可。

## 扫码写入的可选依赖

此功能使用第三方专有加密库及授权组件。仓库只提供自研界面、授权接口、数据核对与写入逻辑。第三方专有组件须由有权使用的构建者自行提供，未包含在本仓库的 GPL 许可中。接入构建另用 [ZXing Core 3.5.3](https://github.com/zxing/zxing/tree/zxing-3.5.3/core) 生成二维码，仓库未随附该 JAR。详见[接入说明](../qr/README.md)。

## C3 底包

底包使用 [MicroPython 1.29.0](https://github.com/micropython/micropython/tree/v1.29.0)、[ESP-IDF 5.5.2](https://github.com/espressif/esp-idf/tree/v5.5.2) 与 Keyra 的[原生 RSSI 模块](../standalone/native/keyra_rssi.c)。构建方式见[底包说明](../standalone/native/README.md)。相关文本包括 [MicroPython](MicroPython-1.29.0.txt)、[ESP-IDF](ESP-IDF-5.5.2.txt)、[Wi-Fi](ESP-WiFi.txt)、[蓝牙](ESP-Bluetooth.txt) 与 [LittleFS](LittleFS.txt)。有关额外组件及各自版权，请参阅 [ESP-IDF 组件说明](https://docs.espressif.com/projects/esp-idf/en/v5.5.2/esp32c3/COPYRIGHT.html) 和对应版本源码。

## Windows 烧录器

烧录助手使用 CPython 3.12.10、PyInstaller 6.22.3、esptool 5.7.0、mpremote 1.29.0、pyserial 3.5 及其依赖。Windows 运行库由相应平台提供。随包 Python 组件的许可文本以组件名称和版本命名，另见 [OpenSSL](OpenSSL-3.0.txt) 与 [libffi](libffi.txt)。本仓库没有修改上述项目的源码。

- [Python 源码](https://www.python.org/downloads/release/python-31210/)
- [esptool 源码](https://github.com/espressif/esptool/tree/v5.7.0)
- [mpremote 源码](https://github.com/micropython/micropython/tree/v1.29.0/tools/mpremote)
- [PyInstaller 源码](https://github.com/pyinstaller/pyinstaller/tree/v6.22.3)
- [构建参数](../flasher/build.ps1) 和 [Python 依赖](../requirements-dev.txt)
