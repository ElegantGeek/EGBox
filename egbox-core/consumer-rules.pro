# EGBox core JNI entry points
-keepclasseswithmembernames class dev.eg.box.core.EgLogNative { native <methods>; }

# 无障碍服务实例：系统按类名绑定，onServiceConnected/onAccessibilityEvent 等回调不能被裁剪。
-keep class dev.eg.box.core.EgBodyA11y { *; }

# EGM 反射调用：工具类的公开方法与 @EgmTool/@EgmToolParam 注解必须保留。
-keep class dev.eg.box.core.EgboxTools { public <methods>; }
-keepclassmembers class dev.eg.box.core.EgboxTools {
    @com.elegantgeek.egm.EgmTool <methods>;
    @com.elegantgeek.egm.EgmToolParam <parameters>;
}

# EGK 保活 SDK
-keep class com.elegantgeek.egk.** { *; }
