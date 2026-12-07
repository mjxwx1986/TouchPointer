# TouchPointer — 录制屏幕手势图标

一个 LSPosed 模块：把 Android 系统「显示触摸操作」的白色小圆点替换成自定义手势图标（默认内置红色小手），主要用于**屏幕录制/教学演示**时手势更清晰。

适配 **Android 17 / HyperOS 4**（原理是 hook `PointerIcon.getLoadedSystemIcon`，向下兼容旧系统兜底资源替换）。

## 功能

- ✅ 启用/关闭替换
- ✅ 图标大小调节（50%–300%）
- ✅ 透明度调节（20%–100%）
- ✅ 触点位置校准（X/Y 微调，用于自定义图标指尖对准）
- ✅ 自定义图标（从相册选择）
- ⚠️ 「点击放大消失」特效：系统触摸点动画在 InputFlinger native 层，Java hook 无法触及；系统自带抬起渐隐

## 使用方法

1. 安装 APK，在 LSPosed 中启用模块，作用域勾选 **系统框架 (android)**
2. 开启开发者选项 → 显示触摸操作
3. 重启手机
4. 打开桌面「录制屏幕手势图标」调整设置（修改后开关一次「显示触摸操作」或重启生效）

## 编译

```
gradle assembleRelease
```

需要 JDK 17 + Android SDK 34。

## 原理

- 小米录屏等录屏应用本身不画触摸点，而是打开系统的 `show_touches` 让系统绘制
- Android 15+ 触摸点图标经 `PointerIcon.getLoadedSystemIcon(context, TYPE_SPOT_TOUCH, ...)` 加载
- 模块在 system_server 中 hook 该方法，返回自定义 `PointerIcon`（指尖热点位于图片中心，保证点哪指哪）

## License

MIT
