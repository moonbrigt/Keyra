# 车机扫码授权与车辆钥匙写入

该模块使用**第三方专有加密库及配套授权组件**。这里只提供自研源码和接入接口。缺少专有组件时，车机会在「设备配对 → 车辆钥匙」给出提示，仍可检查已经配好钥匙的原板。默认版不会打开扫码会话或发送钥匙写入指令。

## 用户操作

1. 确保有权操作目标车和开发板。驻车后保管好原车钥匙，保持车机供电和联网。接入一块 C3，读取板号并选择「绑定当前 C3」。
2. 在已接入专有组件的版本中点「扫码添加车辆钥匙」。使用比亚迪官方 App 扫描车机屏幕上的二维码，在手机上选择车辆并确认授权。无需车机摄像头。
3. 等待车机显示车辆尾号，核对目标板号。若板上已有钥匙，还会显示原车辆尾号。写入会替换原钥匙。车辆或板号不符时取消。
4. 点「核对车辆并写入 C3」，再次确认后保持 USB 连接。回读通过表示板上保存成功，车辆是否认可钥匙仍须驻车后单独检查。配对手机是独立步骤。

授权窗口自发起起最长 110 秒。进入核对页面后有 60 秒确认。离开页面、拔线或超时会取消未确认的操作。写入后失去回执可能意味着板上数据已经改变，应重新读取状态，不会自动再次写入。

## 开发者接入

普通构建直接使用 [离线配置](offline/QrBinding.java)，不需要额外依赖。只有获得相应使用权限并能提供适配器和专有组件时，才使用[接入配置](linked/QrBinding.java)。单独提供一个原生库文件不足以完成授权。

在仓库外准备组件目录。构建脚本只选取下列文件，不会递归打包整个目录。

| 位置 | 用途 |
| --- | --- |
| `OwnerApproval.java` | 必需。位于组件目录根部，包名为 `cn.keyra.integration`，公开类 `OwnerApproval` 实现 [VehicleKeyProvider](../src/VehicleKeyProvider.java)，公开构造器接收 Android 应用 `Context` |
| `provider.jar` | 可选。按许可自行提供的 SDK 字节码，需与 Java 8 和目标 Android 版本兼容 |
| `lib/arm64-v8a/libwbsk_crypto_tool.so` | 可选。仅在 SDK 需要时提供相应架构的授权原生库 |
| `lib/armeabi-v7a/libwbsk_crypto_tool.so` | 可选。适用于支持该架构的授权原生库 |

提供方负责使用有权使用的 SDK 完成官方授权、验证用户确认和有效期，并负责初始化所需的加密组件。若 SDK 还依赖独立资源、其他原生库或系统组件，请先核对其集成要求。此构建脚本不处理 AAR 资源合并，不自动获取任何私有文件。

- 每次扫码新建一个提供方实例。`createQr()` 返回本次授权的二维码文本。应用使用 ZXing 显示二维码，不保存图片。
- `ownerApproved()` 只有在车主明确批准本次请求后才能返回真。扫码、连接成功或收到任意响应均不足以判断批准。必须拒绝过期、未授权、多车或相互矛盾的结果。
- `authorizedVehicle()` 仅返回本次批准的一辆车，按 [KeyProvision.reviewed](../src/KeyProvision.java) 的固定字段和类型校验。不能附加账户信息、会话凭据或整份服务响应。
- `close()` 必须支持重复调用，并能从界面线程迅速停止未完成的请求。清理临时状态，不记录二维码、车辆钥匙、授权响应或账户信息。其他方法在工作线程上执行，应设置有限的网络超时。
- [KeyPanel](../src/KeyPanel.java) 管理扫码、失效和二次确认。[KeyProvision](../src/KeyProvision.java) 在写入前再次核对板号、会话和原钥匙状态，只提交一次并检查保存回执与读回结果。授权适配器不应直接操作 USB。

### 构建

先按[根目录说明](../README.md)准备 JDK 和 Android SDK。另行提供 [ZXing Core 3.5.3](https://github.com/zxing/zxing/tree/zxing-3.5.3/core) 的原始 JAR，构建脚本会核对其 SHA-256。以下示例假定两个环境变量已指向经过核对的外部组件目录和 JAR 文件。

```powershell
./build-android.ps1 -QrProviderDirectory $env:KEYRA_QR_PROVIDER -ZxingJar $env:ZXING_CORE_JAR
```

带组件的构建产物为 `build/Keyra-community-qr-unsigned.apk`。默认版仍为 `build/Keyra-community-unsigned.apk`。请在本地签名，勿把专有组件、签名、车辆信息、账户凭据或含有这些内容的产物提交到仓库。两种构建使用同一社区版包名，覆盖安装时需使用同一签名。

### 验证

[写入测试](../tests/KeyProvisionTest.java) 使用合成数据和模拟 USB 接口，覆盖正常保存、禁止重复写入、换板、会话变化、原钥匙变化、取消、资料错误和回执异常。测试依赖 JUnit 4 和 Robolectric，放在单独的测试源码目录，不随 APK 分发。真实扫码联调还需有权使用的组件、本人账号、对应车辆和可用的开发板。
