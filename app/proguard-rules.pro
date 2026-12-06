-dontwarn org.jetbrains.annotations.**

# LSPosed / Vector 模块相关类：入口类由 assets/xposed_init 按类名反射加载，
# 名字一旦被混淆就再也找不到，必须整包保留。
-keep class com.zikai.qinghe.xposed.** { *; }
-keep class de.robv.android.xposed.** { *; }
-keep class * implements de.robv.android.xposed.IXposedHookLoadPackage { *; }
-keepclassmembers class * implements de.robv.android.xposed.IXposedHookLoadPackage {
    public void handleLoadPackage(...);
}
-keepclassmembers class * extends de.robv.android.xposed.XC_MethodHook {
    protected void beforeHookedMethod(...);
    protected void afterHookedMethod(...);
}
